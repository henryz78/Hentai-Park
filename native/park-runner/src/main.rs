//! Web 端插件运行器的 Rust 实现。一个进程运行一个插件，通过标准输入输出与主服务按行交换 JSON，
//! 协议与 apps/source-runner（Node + WASM QuickJS）完全相同。清单规范化、调用映射和错误规范
//! 由同一份 TypeScript 逻辑（runner_glue.js）在独立的 QuickJS 上下文中执行，这里只负责引擎、定时器、加解密和进程 IO。
mod asset;
mod crypto;
mod sandbox;

use base64::{engine::general_purpose::STANDARD, Engine};
use rquickjs::{
    function::Func, Context, Ctx, Exception, Function, Persistent, Runtime, Value as JsValue,
};
use serde_json::{json, Map, Value};
use std::collections::{HashMap, HashSet};
use std::mem::ManuallyDrop;
use std::io::{BufRead, Read, Write};
use std::path::PathBuf;
use std::process::exit;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

const BRIDGE_INIT: &str = include_str!("js/bridge_init.js");
const NATIVE_BINDING: &str = include_str!("js/native_binding.js");
const REGISTER: &str = include_str!("js/register.js");
// 清单校验用到 TextEncoder 计算 UTF-8 字节数；胶水上下文没有宿主接口，这里提供等价的纯 JS 实现。
const GLUE_PRELUDE: &str = "globalThis.TextEncoder=class TextEncoder{encode(s=''){const o=[];for(const ch of String(s)){let c=ch.codePointAt(0);if(c>=0xd800&&c<=0xdfff)c=0xfffd;if(c<0x80)o.push(c);else if(c<0x800)o.push(0xc0|c>>6,0x80|c&63);else if(c<0x10000)o.push(0xe0|c>>12,0x80|c>>6&63,0x80|c&63);else o.push(0xf0|c>>18,0x80|c>>12&63,0x80|c>>6&63,0x80|c&63)}return new Uint8Array(o)}};";
const MAX_LINE: usize = 32 * 1024 * 1024;

fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

type Failure = Value;

fn fail(code: &str, message: &str) -> Failure {
    json!({"code": code, "message": message})
}

fn timeout_error() -> Failure {
    json!({"code": "TIMEOUT", "message": "isolated execution deadline exceeded", "retryable": true, "details": {"reason": "RECEIVE_TIMEOUT"}})
}

fn engine_error() -> Failure {
    json!({"code": "PARSE", "message": "isolated JavaScript execution failed"})
}

fn cancelled() -> Failure {
    json!({"code": "CANCELLED", "details": {"reason": "CANCELLED"}})
}

fn truthy(value: &Value) -> bool {
    !matches!(value, Value::Null | Value::Bool(false)) && value.as_f64() != Some(0.0) && value.as_str() != Some("")
}

#[derive(Clone)]
struct Limits {
    interrupted: Arc<AtomicBool>,
    deadline: Arc<AtomicU64>,
}

struct Network {
    bridge_id: String,
    invocation: Option<String>,
}

struct Timer {
    id: u64,
    at: u64,
    bridge_id: String,
}

// 进程退出时不释放引擎：QuickJS 在释放运行时会断言所有对象已回收，而退出路径上没必要做这件事。
struct Host {
    runtime: ManuallyDrop<Runtime>,
    plugin: ManuallyDrop<Context>,
    glue: ManuallyDrop<Context>,
    settle: ManuallyDrop<Persistent<Function<'static>>>,
    drain_out: ManuallyDrop<Persistent<Function<'static>>>,
    drain_results: ManuallyDrop<Persistent<Function<'static>>>,
    invoke: ManuallyDrop<Persistent<Function<'static>>>,
    limits: Limits,
    manifest: Value,
    loaded: bool,
    startup_deadline: u64,
    request_deadlines: HashMap<String, u64>,
    aborted: HashSet<String>,
    network: HashMap<String, Network>,
    timers: Vec<Timer>,
    stopped: bool,
}

fn send(message: &Value) {
    let mut out = std::io::stdout().lock();
    let _ = out.write_all(message.to_string().as_bytes());
    let _ = out.write_all(b"\n");
    let _ = out.flush();
}

fn throw<'js, T>(ctx: &Ctx<'js>, message: &str) -> rquickjs::Result<T> {
    Err(Exception::throw_message(ctx, message))
}

fn latin1_chars(bytes: &[u8]) -> String {
    bytes.iter().map(|b| *b as char).collect()
}

fn install_natives<'js>(ctx: &Ctx<'js>) -> rquickjs::Result<()> {
    let g = ctx.globals();
    g.set(
        "__hostBtoa",
        Func::from(|ctx: Ctx<'js>, input: String| -> rquickjs::Result<String> {
            let mut bytes = Vec::with_capacity(input.len());
            for c in input.chars() {
                if (c as u32) > 0xff {
                    return throw(&ctx, "InvalidCharacterError: The string to be encoded contains characters outside of the Latin1 range.");
                }
                bytes.push(c as u32 as u8);
            }
            Ok(STANDARD.encode(bytes))
        }),
    )?;
    g.set(
        "__hostAtob",
        Func::from(|ctx: Ctx<'js>, input: String| -> rquickjs::Result<String> {
            let text: String = input.chars().filter(|c| !matches!(c, '\t' | '\n' | '\u{c}' | '\r' | ' ')).collect();
            if text.len() % 4 == 1 || text.bytes().any(|c| !(c.is_ascii_alphanumeric() || matches!(c, b'+' | b'/' | b'='))) {
                return throw(&ctx, "InvalidCharacterError: The string to be decoded is not correctly encoded.");
            }
            Ok(latin1_chars(&crypto::lenient_base64(&text)))
        }),
    )?;
    g.set(
        "__hostNormalizeEncoding",
        Func::from(|ctx: Ctx<'js>, label: String| -> rquickjs::Result<String> {
            match find_encoding(&label) {
                Some(encoding) => Ok(encoding.name().to_ascii_lowercase()),
                None => throw(&ctx, &format!("The \"{}\" encoding is not supported", label)),
            }
        }),
    )?;
    g.set(
        "__hostTextDecode",
        Func::from(|ctx: Ctx<'js>, label: String, base64: String, flags: i32| -> rquickjs::Result<String> {
            let Some(encoding) = find_encoding(&label) else {
                return throw(&ctx, &format!("The \"{}\" encoding is not supported", label));
            };
            let bytes = if base64.is_empty() { Vec::new() } else { crypto::lenient_base64(&base64) };
            let fatal = flags & 1 != 0;
            let ignore_bom = flags & 2 != 0;
            if !fatal {
                let text = if ignore_bom {
                    encoding.decode_without_bom_handling(&bytes).0.into_owned()
                } else {
                    encoding.decode_with_bom_removal(&bytes).0.into_owned()
                };
                return Ok(text);
            }
            let mut decoder = if ignore_bom { encoding.new_decoder_without_bom_handling() } else { encoding.new_decoder_with_bom_removal() };
            let mut text = String::with_capacity(bytes.len() + 4);
            let (result, _) = decoder.decode_to_string_without_replacement(&bytes, &mut text, true);
            match result {
                encoding_rs::DecoderResult::InputEmpty => Ok(text),
                _ => throw(&ctx, &format!("The encoded data was not valid for encoding {}", encoding.name().to_ascii_lowercase())),
            }
        }),
    )?;
    g.set("__hostTextEncode", Func::from(|input: String| -> String { STANDARD.encode(input.as_bytes()) }))?;
    g.set(
        "__hostRandomBase64",
        Func::from(|n: f64| -> String {
            let n = if n.is_finite() { n.floor().clamp(0.0, 65536.0) as usize } else { 0 };
            if n > 0 { STANDARD.encode(crypto::random_bytes(n)) } else { String::new() }
        }),
    )?;
    g.set("__hostRandomUUID", Func::from(|| -> String { crypto::random_uuid() }))?;
    Ok(())
}

fn find_encoding(label: &str) -> Option<&'static encoding_rs::Encoding> {
    let trimmed = label.trim();
    if trimmed.is_empty() {
        return Some(encoding_rs::UTF_8);
    }
    encoding_rs::Encoding::for_label(trimmed.as_bytes())
}

fn js_to_string(value: JsValue<'_>) -> Option<String> {
    value.as_string().and_then(|s| s.to_string().ok())
}

impl Host {
    /// 对应 index.ts 的 prepareExecution：每次进入引擎前重新计算截止时间。
    fn prepare_execution(&self) -> Result<(), Failure> {
        if self.limits.interrupted.load(Ordering::Relaxed) {
            return Err(timeout_error());
        }
        let active = self.request_deadlines.values().min().copied();
        let now = now_ms();
        let deadline = if self.loaded {
            active.unwrap_or(now + 2000)
        } else {
            self.startup_deadline.min(active.unwrap_or(self.startup_deadline))
        };
        self.limits.deadline.store(deadline, Ordering::Relaxed);
        Ok(())
    }

    fn engine_failure(&self) -> Failure {
        if self.limits.interrupted.load(Ordering::Relaxed) { timeout_error() } else { engine_error() }
    }

    fn run(&self, source: &str, filename: &str) -> Result<Option<String>, Failure> {
        self.prepare_execution()?;
        let result = self.plugin.with(|ctx| {
            let mut options = rquickjs::context::EvalOptions::default();
            options.global = true;
            options.strict = false;
            let value: rquickjs::Result<JsValue> = ctx.eval_with_options(format!("{}", source), options);
            match value {
                Ok(value) => Ok(js_to_string(value)),
                Err(_) => {
                    let caught = ctx.catch();
                    if std::env::var_os("PARK_RUNNER_DEBUG").is_some() {
                        let detail = caught
                            .as_exception()
                            .map(|e| format!("{} {}", e.message().unwrap_or_default(), e.stack().unwrap_or_default()))
                            .unwrap_or_else(|| format!("{caught:?}"));
                        eprintln!("[{filename}] {detail}");
                    }
                    Err(())
                }
            }
        });
        match result {
            Ok(value) => {
                if self.limits.interrupted.load(Ordering::Relaxed) { Err(timeout_error()) } else { Ok(value) }
            }
            Err(()) => Err(self.engine_failure()),
        }
    }

    fn run_asset(&self, asset: &asset::Asset) -> Result<(), Failure> {
        self.prepare_execution()?;
        let done = self.plugin.with(|ctx| asset.eval(&ctx));
        if done.is_err() || self.limits.interrupted.load(Ordering::Relaxed) { Err(self.engine_failure()) } else { Ok(()) }
    }

    fn read(&self, source: &str) -> Result<Value, Failure> {
        let text = self.run(&format!("JSON.stringify({source})"), "read.js")?.unwrap_or_default();
        serde_json::from_str(&text).map_err(|_| engine_error())
    }

    fn call(&self, function: &Persistent<Function<'static>>, args: &[&str]) -> Result<Option<String>, Failure> {
        self.prepare_execution()?;
        let result = self.plugin.with(|ctx| {
            let function = function.clone().restore(&ctx).map_err(|_| ())?;
            let mut builder = rquickjs::function::Args::new(ctx.clone(), args.len());
            for arg in args {
                builder.push_arg(arg.to_string()).map_err(|_| ())?;
            }
            let value: rquickjs::Result<JsValue> = builder.apply(&function);
            match value {
                Ok(value) => Ok(js_to_string(value)),
                Err(_) => {
                    let _ = ctx.catch();
                    Err(())
                }
            }
        });
        match result {
            Ok(value) => {
                if self.limits.interrupted.load(Ordering::Relaxed) { Err(timeout_error()) } else { Ok(value) }
            }
            Err(()) => Err(self.engine_failure()),
        }
    }

    fn glue_call(&self, name: &str, args: &[&str]) -> Result<String, Failure> {
        self.glue
            .with(|ctx| {
                let glue: rquickjs::Object = ctx.globals().get("__glue").map_err(|_| ())?;
                let function: Function = glue.get(name).map_err(|_| ())?;
                let mut builder = rquickjs::function::Args::new(ctx.clone(), args.len());
                for arg in args {
                    builder.push_arg(arg.to_string()).map_err(|_| ())?;
                }
                let value: rquickjs::Result<String> = builder.apply(&function);
                value.map_err(|_| {
                    let _ = ctx.catch();
                })
            })
            .map_err(|_| engine_error())
    }

    fn normalize(&self, error: &Failure) -> Value {
        match self.glue_call("normalizeError", &[&error.to_string()]) {
            Ok(text) => serde_json::from_str(&text).unwrap_or_else(|_| error.clone()),
            Err(_) => error.clone(),
        }
    }

    fn jobs(&self) -> Result<(), Failure> {
        for _ in 0..32 {
            self.prepare_execution()?;
            let mut executed = 0;
            for _ in 0..1024 {
                match self.runtime.execute_pending_job() {
                    Ok(true) => executed += 1,
                    Ok(false) => break,
                    Err(_) => return Err(self.engine_failure()),
                }
            }
            if self.limits.interrupted.load(Ordering::Relaxed) {
                return Err(timeout_error());
            }
            if executed == 0 {
                break;
            }
        }
        Ok(())
    }

    fn send(&mut self, message: Value) {
        if let Some(id) = message.get("id").and_then(Value::as_str) {
            self.request_deadlines.remove(id);
            self.aborted.remove(id);
        }
        send(&message);
    }

    fn settle(&self, id: &str, error: Option<&Value>, result: Option<&Value>) -> Result<(), Failure> {
        let (flag, payload) = match error.filter(|e| truthy(e)) {
            Some(error) => ("1", self.normalize(error)),
            None => ("0", result.cloned().unwrap_or(Value::Null)),
        };
        self.call(&self.settle, &[id, flag, &payload.to_string()])?;
        Ok(())
    }

    fn drain(&mut self) {
        if self.stopped {
            return;
        }
        if let Err(error) = self.drain_inner() {
            let normalized = self.normalize(&error);
            send(&json!({"id": "__runtime__", "error": normalized}));
            exit(1);
        }
    }

    fn drain_inner(&mut self) -> Result<(), Failure> {
        for _ in 0..16 {
            self.jobs()?;
            let raw = self.call(&self.drain_out, &[])?.unwrap_or_else(|| "[]".into());
            let messages: Vec<Value> = serde_json::from_str(&raw).map_err(|_| engine_error())?;
            let mut progressed = false;
            for m in messages {
                progressed = true;
                let id = m.get("id").and_then(Value::as_str).unwrap_or_default().to_string();
                let operation = m.get("operation").and_then(Value::as_str).unwrap_or_default().to_string();
                let args = m.get("args").cloned().unwrap_or(Value::Null);
                let outcome: Result<(), Failure> = (|| {
                    match operation.as_str() {
                        "request" => {
                            let invocation = args.get("invocation").and_then(Value::as_str).map(str::to_string);
                            if let Some(inv) = &invocation {
                                if self.aborted.contains(inv) {
                                    return self.settle(&id, Some(&cancelled()), None);
                                }
                            }
                            let net_id = crypto::random_uuid();
                            self.network.insert(net_id.clone(), Network { bridge_id: id.clone(), invocation });
                            self.send(json!({"id": net_id, "type": "network", "request": args}));
                        }
                        "sleep" => {
                            let timer = args.get("timer").and_then(Value::as_f64).unwrap_or(0.0) as u64;
                            let delay = args.get("delay").and_then(Value::as_f64).unwrap_or(0.0).max(0.0) as u64;
                            self.timers.push(Timer { id: timer, at: now_ms() + delay, bridge_id: id.clone() });
                        }
                        "clearTimer" => {
                            let timer = args.get("timer").and_then(Value::as_f64).unwrap_or(0.0) as u64;
                            self.timers.retain(|t| t.id != timer);
                        }
                        "crypto" => {
                            let op = args.get("op").map(|v| v.as_str().map(str::to_string).unwrap_or_else(|| v.to_string())).unwrap_or_default();
                            let inner = args.get("args").cloned().unwrap_or(Value::Null);
                            match crypto::operation(&op, &inner) {
                                Ok(result) => self.settle(&id, None, Some(&result))?,
                                Err(error) => self.settle(&id, Some(&error), None)?,
                            }
                        }
                        "persist" | "cookies" | "chatRequest" => {
                            let net_id = crypto::random_uuid();
                            self.network.insert(net_id.clone(), Network { bridge_id: id.clone(), invocation: None });
                            self.send(json!({"id": net_id, "type": "native", "operation": operation, "args": args}));
                        }
                        _ => self.settle(&id, Some(&fail("UNSUPPORTED", "unknown host operation")), None)?,
                    }
                    Ok(())
                })();
                if let Err(error) = outcome {
                    if error.get("code").and_then(Value::as_str) == Some("TIMEOUT") && self.limits.interrupted.load(Ordering::Relaxed) {
                        return Err(error);
                    }
                    self.settle(&id, Some(&error), None)?;
                }
            }
            self.jobs()?;
            let raw = self.call(&self.drain_results, &[])?.unwrap_or_else(|| "[]".into());
            let results: Vec<Value> = serde_json::from_str(&raw).map_err(|_| engine_error())?;
            for result in results {
                progressed = true;
                let id = result.get("id").and_then(Value::as_str).unwrap_or_default().to_string();
                if self.aborted.contains(&id) {
                    self.request_deadlines.remove(&id);
                    self.aborted.remove(&id);
                    continue;
                }
                match result.get("error").filter(|e| truthy(e)) {
                    Some(error) => {
                        let normalized = self.normalize(error);
                        self.send(json!({"id": id, "error": normalized}));
                    }
                    None => self.send(result),
                }
            }
            if !progressed {
                break;
            }
        }
        Ok(())
    }

    fn handle(&mut self, line: &str) {
        let Ok(msg) = serde_json::from_str::<Value>(line) else { return };
        let Some(id) = msg.get("id").and_then(Value::as_str).filter(|s| !s.is_empty()).map(str::to_string) else { return };
        if let Err(error) = self.handle_inner(&msg, &id) {
            let normalized = self.normalize(&error);
            self.send(json!({"id": id, "error": normalized}));
        }
    }

    fn handle_inner(&mut self, msg: &Value, id: &str) -> Result<(), Failure> {
        let method = msg.get("method").and_then(Value::as_str);
        if method == Some("abortInvocation") {
            self.request_deadlines.remove(id);
            self.aborted.insert(id.to_string());
            let hits: Vec<String> = self
                .network
                .iter()
                .filter(|(_, entry)| entry.invocation.as_deref() == Some(id))
                .map(|(key, _)| key.clone())
                .collect();
            for key in hits {
                if let Some(entry) = self.network.remove(&key) {
                    self.settle(&entry.bridge_id, Some(&cancelled()), None)?;
                }
            }
            self.drain();
            return Ok(());
        }
        if let Some(method) = method {
            if method != "cancel" {
                let now = now_ms();
                let requested = msg.get("deadlineAt").and_then(Value::as_f64);
                match requested {
                    Some(value) if value > 0.0 && value.fract() == 0.0 && value < 9_007_199_254_740_991.0 => {
                        let deadline = (value as u64).min(now + 300_000);
                        self.request_deadlines.insert(id.to_string(), deadline);
                        if deadline <= now {
                            return Err(timeout_error());
                        }
                    }
                    _ => return Err(fail("CONFIG", "invalid execution deadline")),
                }
            }
        }
        if let Some(entry) = self.network.remove(id) {
            let error = msg.get("error");
            let result = msg.get("result");
            self.settle(&entry.bridge_id, error, result)?;
            self.drain();
            return Ok(());
        }
        match method {
            Some("cancel") => {
                self.stopped = true;
                exit(0);
            }
            Some("manifest") => {
                self.send(json!({"id": id, "result": self.manifest.clone()}));
                return Ok(());
            }
            Some("accountMethods") => {
                let result = self.read(
                    "Object.fromEntries(['login','status','logout','enableManaged'].map(key=>[key,typeof __definition.account?.[key]==='function']))",
                )?;
                self.send(json!({"id": id, "result": result}));
                return Ok(());
            }
            _ => {}
        }
        let flags = json!({
            "reverseResult": method == Some("reverseSearchResult") && self.read("typeof __definition.reverseSearchResult==='function'")? == Value::Bool(true),
            "filterOptions": method == Some("filterOptions") && self.read("typeof __definition.filterOptions==='function'")? == Value::Bool(true),
        });
        let prepared = self.glue_call("prepareInvoke", &[&msg.to_string(), &flags.to_string()])?;
        let prepared: Value = serde_json::from_str(&prepared).map_err(|_| engine_error())?;
        if let Some(error) = prepared.get("error") {
            self.send(json!({"id": id, "error": error}));
            return Ok(());
        }
        let payload = prepared.get("payload").and_then(Value::as_str).ok_or_else(engine_error)?.to_string();
        let invoke = (*self.invoke).clone();
        self.call(&invoke, &[&payload])?;
        self.drain();
        Ok(())
    }

    fn fire_timers(&mut self) {
        let now = now_ms();
        let mut due: Vec<Timer> = Vec::new();
        self.timers.retain_mut(|t| {
            if t.at <= now {
                due.push(Timer { id: t.id, at: t.at, bridge_id: std::mem::take(&mut t.bridge_id) });
                false
            } else {
                true
            }
        });
        due.sort_by_key(|t| t.at);
        for timer in due {
            if self.settle(&timer.bridge_id, None, None).is_err() {
                continue;
            }
            self.drain();
        }
    }
}

fn argument(name: &str) -> Option<String> {
    let args: Vec<String> = std::env::args().collect();
    args.iter().position(|a| a == name).and_then(|i| args.get(i + 1).cloned())
}

fn startup_failure(error: Value, host: Option<&Host>) -> ! {
    let normalized = match host {
        Some(host) => host.normalize(&error),
        None => error,
    };
    send(&json!({"id": "__startup__", "error": normalized}));
    exit(1);
}

fn build_host(plugin_path: &str, runtime_path: &str) -> Result<Host, Failure> {
    let runtime = Runtime::new().map_err(|_| engine_error())?;
    runtime.set_memory_limit(256 * 1024 * 1024);
    runtime.set_max_stack_size(2 * 1024 * 1024);
    let limits = Limits { interrupted: Arc::new(AtomicBool::new(false)), deadline: Arc::new(AtomicU64::new(u64::MAX)) };
    {
        let limits = limits.clone();
        runtime.set_interrupt_handler(Some(Box::new(move || {
            if now_ms() > limits.deadline.load(Ordering::Relaxed) {
                limits.interrupted.store(true, Ordering::Relaxed);
            }
            limits.interrupted.load(Ordering::Relaxed)
        })));
    }
    let plugin = Context::full(&runtime).map_err(|_| engine_error())?;
    let glue = Context::full(&runtime).map_err(|_| engine_error())?;
    let runtime_dir = PathBuf::from(runtime_path).parent().map(PathBuf::from).unwrap_or_default();
    let read = |path: PathBuf, strict| asset::Asset::load(&path, strict).map_err(|_| fail("CONFIG", "runtime asset is unavailable"));
    let source = std::fs::read_to_string(plugin_path).map_err(|_| fail("CONFIG", "plugin path missing"))?;
    if source.len() > 8 * 1024 * 1024 {
        return Err(fail("PARSE", "plugin exceeds size limit"));
    }
    let polyfills = read(runtime_dir.join("polyfills.js"), false)?;
    let runtime_source = read(PathBuf::from(runtime_path), false)?;
    let glue_source = read(runtime_dir.join("runner_glue.js"), true)?;

    // 可信胶水层：独立全局对象，自带 URL 补丁，与插件上下文只交换 JSON 字符串。
    glue.with(|ctx| -> Result<(), Failure> {
        ctx.eval::<(), _>(GLUE_PRELUDE).map_err(|_| engine_error())?;
        glue_source.eval(&ctx).map_err(|_| engine_error())
    })?;

    plugin.with(|ctx| install_natives(&ctx)).map_err(|_| engine_error())?;

    let placeholder = |ctx: &Ctx<'_>| -> Persistent<Function<'static>> {
        let f: Function = ctx.eval("(function(){})").expect("占位函数");
        Persistent::save(ctx, f)
    };
    let (placeholder_a, placeholder_b, placeholder_c, placeholder_d) = plugin.with(|ctx| (placeholder(&ctx), placeholder(&ctx), placeholder(&ctx), placeholder(&ctx)));
    let mut host = Host {
        runtime: ManuallyDrop::new(runtime),
        plugin: ManuallyDrop::new(plugin),
        glue: ManuallyDrop::new(glue),
        settle: ManuallyDrop::new(placeholder_a),
        drain_out: ManuallyDrop::new(placeholder_b),
        drain_results: ManuallyDrop::new(placeholder_c),
        invoke: ManuallyDrop::new(placeholder_d),
        limits,
        manifest: Value::Null,
        loaded: false,
        startup_deadline: now_ms() + 10_000,
        request_deadlines: HashMap::new(),
        aborted: HashSet::new(),
        network: HashMap::new(),
        timers: Vec::new(),
        stopped: false,
    };

    host.run(BRIDGE_INIT, "bridge-init.js")?;
    let handles = host.plugin.with(|ctx| -> Result<[Persistent<Function<'static>>; 4], ()> {
        let bridge: rquickjs::Object = ctx.globals().get("__bridge").map_err(|_| ())?;
        let mut out = Vec::new();
        for name in ["settle", "drainOut", "drainResults", "invoke"] {
            let f: Function = bridge.get(name).map_err(|_| ())?;
            out.push(Persistent::save(&ctx, f));
        }
        let [a, b, c, d]: [Persistent<Function<'static>>; 4] = out.try_into().map_err(|_| ())?;
        Ok([a, b, c, d])
    });
    let [settle, drain_out, drain_results, invoke] = handles.map_err(|_| engine_error())?;
    host.settle = ManuallyDrop::new(settle);
    host.drain_out = ManuallyDrop::new(drain_out);
    host.drain_results = ManuallyDrop::new(drain_results);
    host.invoke = ManuallyDrop::new(invoke);

    host.run_asset(&polyfills)?;
    host.run_asset(&runtime_source)?;
    host.run(NATIVE_BINDING, "native-binding.js")?;
    host.run(&normalize_export(&source), "plugin.js")?;
    host.run(REGISTER, "register.js")?;

    let raw = host.read(
        "({...Park.manifest(__definition.key),account:__definition.account?{...Park.manifest(__definition.key).account,registerUrl:__definition.account.registerUrl}:null,navigationDomains:__definition.navigationDomains,frameDomains:__definition.frameDomains})",
    )?;
    let declared = host.read("__definition.capabilities || {}")?;
    let names = host.glue_call("capabilityNames", &[])?;
    let available = host.read(&format!("Object.fromEntries({names}.map(k=>[k,typeof __definition[k]==='function']))"))?;
    let initialised = host.glue_call("initManifest", &[&raw.to_string(), &declared.to_string(), &available.to_string()])?;
    let initialised: Value = serde_json::from_str(&initialised).map_err(|_| engine_error())?;
    if let Some(error) = initialised.get("error") {
        if std::env::var_os("PARK_RUNNER_DEBUG").is_some() {
            eprintln!("[manifest] {}", initialised.get("debug").and_then(Value::as_str).unwrap_or_default());
        }
        return Err(error.clone());
    }
    host.manifest = initialised.get("manifest").cloned().unwrap_or(Value::Null);
    host.loaded = true;
    Ok(host)
}

/// 等价于 source.replace(/^\s*export\s+default\s+/, 'globalThis.__moduleExport = ')。
fn normalize_export(source: &str) -> String {
    let is_space = |c: char| c.is_whitespace() || c == '\u{feff}';
    let rest = source.trim_start_matches(is_space);
    let Some(rest) = rest.strip_prefix("export") else { return source.to_string() };
    let after = rest.trim_start_matches(is_space);
    if after.len() == rest.len() {
        return source.to_string();
    }
    let Some(rest) = after.strip_prefix("default") else { return source.to_string() };
    let after = rest.trim_start_matches(is_space);
    if after.len() == rest.len() {
        return source.to_string();
    }
    format!("globalThis.__moduleExport = {after}")
}

enum Input {
    Line(String),
    Eof,
    TooLong,
}

fn main() {
    if let Some(directory) = argument("--precompile") {
        if let Err(error) = asset::precompile(directory.as_ref()) {
            eprintln!("{error}");
            exit(1);
        }
        return;
    }
    let Some(plugin_path) = argument("--plugin") else {
        startup_failure(fail("CONFIG", "plugin path missing"), None)
    };
    let runtime_path = argument("--runtime").unwrap_or_else(|| "../../../assets/runtime/park_runtime.js".into());
    let mut host = match build_host(&plugin_path, &runtime_path) {
        Ok(host) => host,
        Err(error) => startup_failure(error, None),
    };

    // 资源文件都已读入，之后不再需要访问文件系统和网络。
    let notes = sandbox::enter();
    if std::env::var_os("PARK_RUNNER_DEBUG").is_some() {
        eprintln!("[sandbox] {}", notes.join("; "));
    }
    if std::env::var_os("PARK_RUNNER_SELFTEST").is_some() {
        sandbox::selftest();
    }
    let (tx, rx) = mpsc::channel::<Input>();
    thread::spawn(move || {
        let stdin = std::io::stdin();
        let mut reader = stdin.lock();
        loop {
            let mut buffer = Vec::new();
            let read = (&mut reader).take(MAX_LINE as u64 + 1).read_until(b'\n', &mut buffer);
            match read {
                Ok(0) | Err(_) => {
                    let _ = tx.send(Input::Eof);
                    return;
                }
                Ok(_) => {
                    if buffer.len() > MAX_LINE && !buffer.ends_with(b"\n") {
                        let _ = tx.send(Input::TooLong);
                        return;
                    }
                    let line = String::from_utf8_lossy(&buffer).trim_end_matches(['\n', '\r']).to_string();
                    if tx.send(Input::Line(line)).is_err() {
                        return;
                    }
                }
            }
        }
    });

    loop {
        let now = now_ms();
        let mut wait = Duration::from_secs(3600);
        for timer in &host.timers {
            wait = wait.min(Duration::from_millis(timer.at.saturating_sub(now)));
        }
        if !host.request_deadlines.is_empty() {
            wait = wait.min(Duration::from_millis(100));
        }
        match rx.recv_timeout(wait) {
            Ok(Input::Line(line)) => host.handle(&line),
            Ok(Input::Eof) | Err(RecvTimeoutError::Disconnected) => exit(0),
            Ok(Input::TooLong) => exit(1),
            Err(RecvTimeoutError::Timeout) => {
                host.fire_timers();
                if !host.request_deadlines.is_empty() {
                    host.drain();
                }
            }
        }
    }
}

#[allow(dead_code)]
fn _unused(_: Map<String, Value>) {}

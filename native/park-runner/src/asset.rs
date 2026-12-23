//! 随镜像发布的固定脚本（polyfills、运行时、胶水层）。每个插件进程都要执行它们，启动时间几乎全花在重复编译上，
//! 所以构建镜像时用同一个可执行文件预编译成字节码（`--precompile <目录>`），放在脚本旁边的 .qbc 文件里。
//! 文件开头是源码的校验值，只用来发现过期：缺失、过期或引擎版本不符时照旧编译源码。插件脚本从不使用字节码。
//! 字节码不带源码文本以省内存，因此这些脚本里的函数 toString() 看不到原文。
use rquickjs::{context::EvalOptions, qjs, Context, Ctx, Runtime};
use std::ffi::CString;
use std::hash::{DefaultHasher, Hash, Hasher};
use std::path::{Path, PathBuf};

/// 胶水层按严格模式执行，其余与浏览器脚本一致。
const ASSETS: [(&str, bool); 3] = [("polyfills.js", false), ("park_runtime.js", false), ("runner_glue.js", true)];
const DIGEST: usize = 8;

pub struct Asset {
    source: String,
    strict: bool,
    code: Option<Vec<u8>>,
}

fn digest(source: &str) -> [u8; DIGEST] {
    let mut hasher = DefaultHasher::new();
    source.hash(&mut hasher);
    hasher.finish().to_le_bytes()
}

fn code_path(path: &Path) -> PathBuf {
    path.with_extension("qbc")
}

impl Asset {
    pub fn load(path: &Path, strict: bool) -> std::io::Result<Self> {
        let source = std::fs::read_to_string(path)?;
        let code = std::fs::read(code_path(path))
            .ok()
            .filter(|code| code.len() > DIGEST && code[..DIGEST] == digest(&source));
        Ok(Self { source, strict, code })
    }

    pub fn eval(&self, ctx: &Ctx<'_>) -> Result<(), ()> {
        if let Some(code) = &self.code {
            // 字节码只来自镜像内与脚本同目录的文件，和脚本本身同样可信。
            unsafe {
                let raw = ctx.as_raw().as_ptr();
                let function = qjs::JS_ReadObject(raw, code[DIGEST..].as_ptr(), (code.len() - DIGEST) as _, qjs::JS_READ_OBJ_BYTECODE as _);
                if !qjs::JS_IsException(function) {
                    let value = qjs::JS_EvalFunction(raw, function);
                    if qjs::JS_IsException(value) {
                        let _ = ctx.catch();
                        return Err(());
                    }
                    qjs::JS_FreeValue(raw, value);
                    return Ok(());
                }
            }
            let _ = ctx.catch();
        }
        let mut options = EvalOptions::default();
        options.strict = self.strict;
        ctx.eval_with_options::<(), _>(self.source.as_str(), options).map_err(|_| {
            let _ = ctx.catch();
        })
    }

    fn compile(&self, ctx: &Ctx<'_>) -> Option<Vec<u8>> {
        let source = CString::new(self.source.as_str()).ok()?;
        let strict = if self.strict { qjs::JS_EVAL_FLAG_STRICT } else { 0 };
        let flags = qjs::JS_EVAL_TYPE_GLOBAL | qjs::JS_EVAL_FLAG_COMPILE_ONLY | strict;
        let mut out = digest(&self.source).to_vec();
        unsafe {
            let raw = ctx.as_raw().as_ptr();
            let function = qjs::JS_Eval(raw, source.as_ptr(), self.source.len() as _, c"eval_script".as_ptr(), flags as _);
            if qjs::JS_IsException(function) {
                return None;
            }
            let mut size = 0;
            let code = qjs::JS_WriteObject(raw, &mut size, function, (qjs::JS_WRITE_OBJ_BYTECODE | qjs::JS_WRITE_OBJ_STRIP_SOURCE) as _);
            qjs::JS_FreeValue(raw, function);
            if code.is_null() {
                return None;
            }
            out.extend_from_slice(std::slice::from_raw_parts(code, size as usize));
            qjs::js_free(raw, code.cast());
        }
        Some(out)
    }
}

/// 预编译目录中的全部固定脚本。
pub fn precompile(directory: &Path) -> Result<(), String> {
    for (name, strict) in ASSETS {
        let path = directory.join(name);
        let asset = Asset::load(&path, strict).map_err(|error| format!("{name}: {error}"))?;
        let runtime = Runtime::new().map_err(|error| error.to_string())?;
        let context = Context::full(&runtime).map_err(|error| error.to_string())?;
        let code = context.with(|ctx| asset.compile(&ctx)).ok_or(format!("{name}: compile failed"))?;
        std::fs::write(code_path(&path), code).map_err(|error| format!("{name}: {error}"))?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bytecode_matches_source_and_goes_stale_with_it() {
        let directory = std::env::temp_dir().join(format!("park-runner-asset-{}", std::process::id()));
        std::fs::create_dir_all(&directory).unwrap();
        for (name, _) in ASSETS {
            std::fs::write(directory.join(name), "globalThis.answer = (function () { return this === undefined ? 1 : 2; })();").unwrap();
        }
        precompile(&directory).unwrap();
        let answer = |asset: &Asset| {
            let context = Context::full(&Runtime::new().unwrap()).unwrap();
            context.with(|ctx| {
                asset.eval(&ctx).unwrap();
                ctx.globals().get::<_, i32>("answer").unwrap()
            })
        };
        for (name, strict) in ASSETS {
            let mut asset = Asset::load(&directory.join(name), strict).unwrap();
            assert!(asset.code.is_some());
            assert_eq!(answer(&asset), if strict { 1 } else { 2 });
            // 字节码损坏时退回源码。
            asset.code.as_mut().unwrap()[DIGEST] ^= 0xff;
            assert_eq!(answer(&asset), if strict { 1 } else { 2 });
            std::fs::write(directory.join(name), "globalThis.answer = 3;").unwrap();
            let changed = Asset::load(&directory.join(name), strict).unwrap();
            assert!(changed.code.is_none());
            assert_eq!(answer(&changed), 3);
        }
        std::fs::remove_dir_all(&directory).unwrap();
    }
}

//! 与 apps/source-runner/src/crypto.ts 逐项对应的加解密操作。字节编码与上限保持一致。
use aes::cipher::generic_array::GenericArray;
use aes::cipher::{BlockDecrypt, KeyInit};
use aes::{Aes128, Aes192, Aes256};
use aes_gcm::aead::{consts::U12, Aead, Payload};
use aes_gcm::AesGcm;
use hmac::{Hmac, Mac};
use md5::Md5;
use serde_json::{json, Value};
use sha1::Sha1;
use sha2::{Digest, Sha256};

pub fn fail(code: &str) -> Value {
    json!({"code": code, "message": "Invalid cryptographic operation", "retryable": false})
}

pub fn random_bytes(n: usize) -> Vec<u8> {
    let mut out = vec![0u8; n];
    if n > 0 {
        getrandom::fill(&mut out).expect("系统随机数不可用");
    }
    out
}

pub fn random_uuid() -> String {
    let mut b = random_bytes(16);
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let h = hex::encode(&b);
    format!("{}-{}-{}-{}-{}", &h[0..8], &h[8..12], &h[12..16], &h[16..20], &h[20..32])
}

/// JS 的 String(value)：字符串原样，其余按 JSON 文本。
fn js_string(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        Value::Null => "null".into(),
        other => other.to_string(),
    }
}

fn bytes_json(bytes: &[u8]) -> Value {
    Value::Array(bytes.iter().map(|b| Value::from(*b)).collect())
}

/// Node 的 Buffer.from(text, 'base64')：忽略空白与非法字符，兼容 URL 安全字符，遇到 '=' 结束。
pub fn lenient_base64(text: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len() * 3 / 4);
    let mut acc: u32 = 0;
    let mut bits = 0;
    for c in text.bytes() {
        let v = match c {
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            b'=' => break,
            _ => continue,
        };
        acc = (acc << 6) | v as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    out
}

fn hex_arg(args: &Value, name: &str, lengths: Option<&[usize]>, maximum: usize, empty: bool) -> Result<Vec<u8>, Value> {
    let raw = args.get(name).and_then(Value::as_str).ok_or_else(|| fail("CONFIG"))?;
    let valid = raw.len() <= maximum * 2
        && raw.len() % 2 == 0
        && (empty || !raw.is_empty())
        && raw.bytes().all(|c| c.is_ascii_hexdigit());
    if !valid {
        return Err(fail("CONFIG"));
    }
    let bytes = hex::decode(raw).map_err(|_| fail("CONFIG"))?;
    if let Some(allowed) = lengths {
        if !allowed.contains(&bytes.len()) {
            return Err(fail("CONFIG"));
        }
    }
    Ok(bytes)
}

type Aes192Gcm = AesGcm<Aes192, U12>;

fn gcm(encrypt: bool, key: &[u8], iv: &[u8], data: &[u8], aad: &[u8]) -> Result<Vec<u8>, Value> {
    use aes_gcm::aead::generic_array::GenericArray as G;
    let nonce = G::from_slice(iv);
    let payload = Payload { msg: data, aad };
    macro_rules! run {
        ($ty:ty) => {{
            let cipher = <$ty>::new_from_slice(key).map_err(|_| fail("CONFIG"))?;
            if encrypt { cipher.encrypt(nonce, payload) } else { cipher.decrypt(nonce, payload) }
        }};
    }
    let result = match key.len() {
        16 => run!(aes_gcm::Aes128Gcm),
        24 => run!(Aes192Gcm),
        _ => run!(aes_gcm::Aes256Gcm),
    };
    result.map_err(|_| fail("PARSE"))
}

fn ecb_decrypt(key: &[u8], data: &[u8]) -> Vec<u8> {
    let mut out = data.to_vec();
    macro_rules! run {
        ($ty:ty) => {{
            let cipher = <$ty>::new_from_slice(key).expect("密钥长度已校验");
            for block in out.chunks_exact_mut(16) {
                cipher.decrypt_block(GenericArray::from_mut_slice(block));
            }
        }};
    }
    match key.len() {
        16 => run!(Aes128),
        24 => run!(Aes192),
        _ => run!(Aes256),
    }
    out
}

pub fn operation(op: &str, args: &Value) -> Result<Value, Value> {
    match op {
        "randomBytes" => {
            let n = args.get("length").and_then(Value::as_f64).unwrap_or(f64::NAN);
            if !(n.fract() == 0.0 && (1.0..=65536.0).contains(&n)) {
                return Err(fail("CONFIG"));
            }
            Ok(bytes_json(&random_bytes(n as usize)))
        }
        "uuid" => Ok(Value::String(random_uuid())),
        "md5Hex" => {
            let text = args.get("text").unwrap_or(&Value::Null);
            let one = |value: &Value| hex::encode(Md5::digest(js_string(value).as_bytes()));
            Ok(match text {
                Value::Array(items) => Value::Array(items.iter().map(|v| Value::String(one(v))).collect()),
                other => Value::String(one(other)),
            })
        }
        "sha256Hex" => Ok(Value::String(hex::encode(Sha256::digest(
            js_string(args.get("text").unwrap_or(&Value::Null)).as_bytes(),
        )))),
        "hmacSha256Hex" => {
            let key = js_string(args.get("key").unwrap_or(&Value::Null));
            let mut mac = <Hmac<Sha256> as Mac>::new_from_slice(key.as_bytes()).map_err(|_| fail("CONFIG"))?;
            mac.update(js_string(args.get("text").unwrap_or(&Value::Null)).as_bytes());
            Ok(Value::String(hex::encode(mac.finalize().into_bytes())))
        }
        "digestBytes" => {
            let algorithm = js_string(args.get("algorithm").unwrap_or(&Value::Null));
            let list = args.get("bytes").and_then(Value::as_array);
            let bytes: Option<Vec<u8>> = list.and_then(|items| {
                if items.len() > 2 * 1024 * 1024 {
                    return None;
                }
                items.iter().map(|v| v.as_u64().filter(|n| *n <= 255).map(|n| n as u8)).collect()
            });
            let bytes = match (algorithm.as_str(), bytes) {
                ("sha1" | "sha256", Some(bytes)) => bytes,
                _ => return Err(fail("CONFIG")),
            };
            Ok(bytes_json(&if algorithm == "sha1" { Sha1::digest(&bytes).to_vec() } else { Sha256::digest(&bytes).to_vec() }))
        }
        "aesEcbDecrypt" => {
            let key = js_string(args.get("key").unwrap_or(&Value::Null)).into_bytes();
            if ![16, 24, 32].contains(&key.len()) {
                return Err(fail("CONFIG"));
            }
            let cipher_bytes = lenient_base64(&js_string(args.get("base64").unwrap_or(&Value::Null)));
            if cipher_bytes.is_empty() || cipher_bytes.len() % 16 != 0 {
                return Err(fail("PARSE"));
            }
            let mut plain = ecb_decrypt(&key, &cipher_bytes);
            if let Some(&pad) = plain.last() {
                let pad = pad as usize;
                if pad > 0 && pad <= 16 && plain.len() >= pad {
                    if plain[plain.len() - pad..].iter().all(|b| *b as usize == pad) {
                        plain.truncate(plain.len() - pad);
                    }
                } else if pad == 0 {
                    while plain.last() == Some(&0) {
                        plain.pop();
                    }
                }
            }
            // TextDecoder('utf-8', {fatal:false}) 会去掉开头的 BOM。
            let slice = plain.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(&plain);
            Ok(Value::String(String::from_utf8_lossy(slice).into_owned()))
        }
        "aesGcmEncrypt" | "aesGcmDecrypt" => {
            let encrypt = op == "aesGcmEncrypt";
            let key = hex_arg(args, "key", Some(&[16, 24, 32]), 4096, false)?;
            let iv = hex_arg(args, "iv", Some(&[12]), 4096, false)?;
            let data = if encrypt {
                hex_arg(args, "plaintext", None, 4080, true)?
            } else {
                hex_arg(args, "ciphertext", None, 4096, false)?
            };
            let aad = if args.get("aad").is_none() { Vec::new() } else { hex_arg(args, "aad", None, 4096, true)? };
            if !encrypt && data.len() < 16 {
                return Err(fail("CONFIG"));
            }
            Ok(bytes_json(&gcm(encrypt, &key, &iv, &data, &aad)?))
        }
        _ => Err(fail("UNSUPPORTED")),
    }
}

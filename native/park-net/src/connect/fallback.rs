use super::{connect_addr, http1_tls_config};
use crate::{public_address, Error, Transport};
use bytes::Bytes;
use http_body_util::{BodyExt, Empty, Limited};
use hyper_util::rt::TokioIo;
use rustls::ClientConfig;
use serde_json::Value;
use std::{
    net::{Ipv4Addr, SocketAddr},
    sync::Arc,
    time::Duration,
};
use url::Url;

// A separate, bounded HTTPS request. Never inherit site headers, redirects,
// cookies or the site's connection pool. Apply the resolver's own proxy rules.
pub(super) async fn resolve(
    host: &str,
    transport: &Transport,
    config: &ClientConfig,
) -> Result<Vec<SocketAddr>, Error> {
    let name = host.trim_end_matches('.');
    if name.len() > 253
        || !name.split('.').all(|label| {
            (1..=63).contains(&label.len())
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
    {
        return Err(Error::Dns);
    }
    tokio::time::timeout(
        Duration::from_secs(5),
        query(name, transport, http1_tls_config(config)),
    )
    .await
    .map_err(|_| Error::Dns)?
}

async fn query(
    name: &str,
    transport: &Transport,
    config: Arc<ClientConfig>,
) -> Result<Vec<SocketAddr>, Error> {
    let resolver = Url::parse("https://dns.google/").map_err(|_| Error::Dns)?;
    let proxy = transport
        .proxy_for(&resolver)
        .await
        .map_err(|_| Error::Dns)?;
    let (socket, _) = connect_addr(
        ([8, 8, 8, 8], 443).into(),
        "dns.google".into(),
        proxy,
        true,
        config,
    )
    .await
    .map_err(|_| Error::Dns)?;
    let (mut sender, connection) = hyper::client::conn::http1::handshake(TokioIo::new(socket))
        .await
        .map_err(|_| Error::Dns)?;
    let request = http::Request::get(format!("/resolve?name={name}&type=A"))
        .header("Host", "dns.google")
        .header("Accept", "application/dns-json")
        .body(Empty::<Bytes>::new())
        .map_err(|_| Error::Dns)?;
    // Poll the connection inline so dropping the caller also drops the TLS socket.
    let receive = async {
        let response = sender.send_request(request).await.map_err(|_| Error::Dns)?;
        if response.status() != 200 {
            return Err(Error::Dns);
        }
        let data = Limited::new(response.into_body(), 16384)
            .collect()
            .await
            .map_err(|_| Error::Dns)?;
        parse(name, &data.to_bytes())
    };
    tokio::pin!(receive);
    tokio::select! {
        result = &mut receive => result,
        _ = connection => receive.await,
    }
}

fn parse(name: &str, body: &[u8]) -> Result<Vec<SocketAddr>, Error> {
    let json: Value = serde_json::from_slice(body).map_err(|_| Error::Dns)?;
    if json["Status"] != 0
        || json["TC"] != false
        || json["Question"].as_array().map(Vec::len) != Some(1)
        || json["Question"][0]["type"] != 1
        || json["Question"][0]["name"] != format!("{name}.")
    {
        return Err(Error::Dns);
    }
    let records = json["Answer"].as_array().ok_or(Error::Dns)?;
    let mut owner = json["Question"][0]["name"].as_str().ok_or(Error::Dns)?;
    for _ in 0..8 {
        let Some(alias) = records
            .iter()
            .find(|r| r["type"] == 5 && r["name"] == owner)
        else {
            break;
        };
        owner = alias["data"].as_str().ok_or(Error::Dns)?;
    }
    let mut out = Vec::new();
    for r in records
        .iter()
        .filter(|r| r["type"] == 1 && r["name"] == owner)
    {
        if let Some(ip) = r["data"].as_str().and_then(|s| s.parse::<Ipv4Addr>().ok()) {
            let addr = SocketAddr::from((ip, 443));
            if public_address(addr.ip()) && !out.contains(&addr) {
                out.push(addr);
            }
            if out.len() == 8 {
                break;
            }
        }
    }
    if out.is_empty() {
        Err(Error::Dns)
    } else {
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn only_answers_for_the_question_or_its_alias_are_used() {
        let mut message = json!({
            "Status":0, "TC":false, "Question":[{"name":"demo.example.","type":1}],
            "Answer":[
                {"name":"other.example.","type":1,"data":"1.1.1.1"},
                {"name":"demo.example.","type":5,"data":"alias.example."},
                {"name":"alias.example.","type":1,"data":"127.0.0.1"},
                {"name":"alias.example.","type":1,"data":"198.18.0.2"}
            ]
        });
        let decode = |v: &Value| parse("demo.example", v.to_string().as_bytes());
        assert_eq!(decode(&message), Err(Error::Dns));
        message["Answer"][3] = json!({"name":"alias.example.","type":1,"data":"8.8.8.8"});
        assert_eq!(decode(&message), Ok(vec![([8, 8, 8, 8], 443).into()]));
        for (field, value) in [
            ("Status", json!(3)),
            ("TC", json!(true)),
            ("Question", json!([])),
        ] {
            let mut invalid = message.clone();
            invalid[field] = value;
            assert_eq!(decode(&invalid), Err(Error::Dns));
        }
        assert_eq!(
            parse("other.example", message.to_string().as_bytes()),
            Err(Error::Dns)
        );
    }
}

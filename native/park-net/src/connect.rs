mod fallback;
use crate::{policy::public_address, Error, Transport};
use base64::{engine::general_purpose::STANDARD, Engine};
use percent_encoding::percent_decode_str;
use rustls::{pki_types::ServerName, ClientConfig};
use std::net::{IpAddr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::{lookup_host, TcpStream};
use tokio::task::JoinSet;
use tokio_rustls::TlsConnector;
use url::Url;

pub(crate) trait Stream: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> Stream for T {}
pub(crate) type Socket = Box<dyn Stream>;

async fn tls(io: Socket, host: &str, config: Arc<ClientConfig>) -> Result<(Socket, bool), Error> {
    let name = ServerName::try_from(host.to_owned()).map_err(|_| Error::Blocked)?;
    let stream = TlsConnector::from(config)
        .connect(name, io)
        .await
        .map_err(|_| Error::Tls)?;
    let h2 = stream.get_ref().1.alpn_protocol() == Some(b"h2".as_slice());
    Ok((Box::new(stream), h2))
}

pub(crate) fn http1_tls_config(config: &ClientConfig) -> Arc<ClientConfig> {
    let mut proxy_cfg = config.clone();
    proxy_cfg.alpn_protocols = vec![b"http/1.1".to_vec()];
    Arc::new(proxy_cfg)
}

pub(crate) fn proxy_authorization(proxy: &Url) -> Result<Option<String>, Error> {
    if proxy.username().is_empty() && proxy.password().is_none() {
        return Ok(None);
    }
    let user = percent_decode_str(proxy.username())
        .decode_utf8()
        .map_err(|_| Error::Blocked)?;
    let password = percent_decode_str(proxy.password().unwrap_or_default())
        .decode_utf8()
        .map_err(|_| Error::Blocked)?;
    if user.is_empty()
        || user.contains(':')
        || user.chars().chain(password.chars()).any(char::is_control)
    {
        return Err(Error::Blocked);
    }
    Ok(Some(STANDARD.encode(format!("{user}:{password}"))))
}

async fn tunnel(proxy: &Url, target: &str, config: Arc<ClientConfig>) -> Result<Socket, Error> {
    let host = proxy
        .host_str()
        .ok_or(Error::Blocked)?
        .trim_matches(['[', ']']);
    let port = proxy.port_or_known_default().ok_or(Error::Blocked)?;
    let mut io: Socket = Box::new(
        TcpStream::connect((host, port))
            .await
            .map_err(|_| Error::Proxy)?,
    );
    if proxy.scheme() == "https" {
        (io, _) = tls(io, host, http1_tls_config(&config)).await?;
    }
    // Keep proxy credentials outside the origin request and its redirect chain.
    let mut request = format!("CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n");
    if let Some(auth) = proxy_authorization(proxy)? {
        request.push_str(&format!("Proxy-Authorization: Basic {auth}\r\n"));
    }
    request.push_str("\r\n");
    io.write_all(request.as_bytes())
        .await
        .map_err(|_| Error::Proxy)?;
    let mut reply = Vec::new();
    while !reply.ends_with(b"\r\n\r\n") {
        if reply.len() >= 8192 {
            return Err(Error::Limit);
        }
        reply.push(io.read_u8().await.map_err(|_| Error::Proxy)?);
    }
    let line = reply.split(|&b| b == b'\r').next().ok_or(Error::Proxy)?;
    let mut columns = line.split(|&b| b == b' ');
    if !matches!(columns.next(), Some(b"HTTP/1.1" | b"HTTP/1.0")) || columns.next() != Some(b"200")
    {
        return Err(Error::Proxy);
    }
    Ok(io)
}

#[derive(Clone)]
pub(crate) enum AddressPolicy {
    Custom(Url),
    AllPublic,
    SiteDnsFallback,
    Model,
}

pub(crate) fn proxy_host_allowed(host: &str, policy: &AddressPolicy) -> bool {
    if host.is_empty()
        || host
            .bytes()
            .any(|b| b.is_ascii_control() || b.is_ascii_whitespace())
    {
        return false;
    }
    if matches!(policy, AddressPolicy::Model) {
        return true;
    }
    if let Ok(ip) = host.parse::<IpAddr>() {
        return public_address(ip);
    }
    let lower = host.trim_end_matches('.').to_ascii_lowercase();
    lower.contains('.')
        && !matches!(lower.as_str(), "localhost" | "ip6-localhost")
        && !lower.ends_with(".localhost")
        && !lower.ends_with(".local")
        && !lower.ends_with(".internal")
        && !lower.ends_with(".home.arpa")
        && !lower.ends_with(".onion")
}

fn fake_ip(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(ip) => matches!(ip.octets(), [198, 18 | 19, _, _]),
        IpAddr::V6(ip) => matches!(
            ip.segments()[..3],
            [0xfdfe, 0xdcba, 0x9876] | [0x2001, 2, 0]
        ),
    }
}

fn filter_public_addresses(addresses: &mut Vec<SocketAddr>, allow_fake: bool) -> Result<(), Error> {
    let dns_failure = addresses.iter().all(|addr| {
        let ip = addr.ip().to_canonical();
        ip.is_loopback() || ip.is_unspecified() || fake_ip(ip)
    });
    addresses.retain(|addr| public_address(addr.ip()) || (allow_fake && fake_ip(addr.ip())));
    if !addresses.is_empty() {
        Ok(())
    } else if dns_failure {
        Err(Error::Dns)
    } else {
        Err(Error::Blocked)
    }
}

fn interleave_addresses(addresses: Vec<SocketAddr>) -> Vec<SocketAddr> {
    if addresses.len() <= 1 {
        return addresses;
    }
    let first_v6 = addresses[0].is_ipv6();
    let (mut primary, mut secondary): (Vec<_>, Vec<_>) = addresses
        .into_iter()
        .partition(|addr| addr.is_ipv6() == first_v6);
    let mut out = Vec::with_capacity(primary.len() + secondary.len());
    let mut p = primary.drain(..);
    let mut s = secondary.drain(..);
    loop {
        match (p.next(), s.next()) {
            (Some(a), Some(b)) => {
                out.push(a);
                out.push(b);
            }
            (Some(a), None) => {
                out.push(a);
                out.extend(p);
                break;
            }
            (None, Some(b)) => {
                out.push(b);
                out.extend(s);
                break;
            }
            (None, None) => break,
        }
    }
    out
}

pub(crate) async fn connect_addr(
    address: SocketAddr,
    host: String,
    proxy: Option<Url>,
    https: bool,
    config: Arc<ClientConfig>,
) -> Result<(Socket, bool), Error> {
    tokio::time::timeout(
        Duration::from_secs(if proxy.is_some() { 10 } else { 6 }),
        async move {
            let socket: Socket = if let Some(proxy) = proxy {
                tunnel(&proxy, &address.to_string(), config.clone()).await?
            } else {
                let stream = TcpStream::connect(address)
                    .await
                    .map_err(|_| Error::Connection)?;
                if stream.peer_addr().map_err(|_| Error::Network)? != address {
                    return Err(Error::Blocked);
                }
                Box::new(stream)
            };
            if https {
                tls(socket, &host, config).await
            } else {
                Ok((socket, false))
            }
        },
    )
    .await
    .map_err(|_| Error::Timeout)?
}

fn model_lan(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_private(),
        IpAddr::V6(v6) => v6.is_unique_local() && !fake_ip(ip),
    }
}

pub(crate) fn model_host_allowed(url: &Url) -> bool {
    let ip = match url.host() {
        Some(url::Host::Ipv4(ip)) => IpAddr::V4(ip),
        Some(url::Host::Ipv6(ip)) => IpAddr::V6(ip),
        Some(url::Host::Domain(name)) => return !name.trim_matches('.').is_empty(),
        None => return false,
    };
    matches!(url.host_str(), Some("127.0.0.1" | "[::1]"))
        || model_lan(ip)
        || (url.scheme() == "https" && public_address(ip))
}

/// 只有用户配置的模型连接可访问内网。HTTP 域名须全部解析到私网，直接使用校验后的地址。
pub(crate) async fn connect_model(
    transport: &Transport,
    url: &Url,
    config: Arc<ClientConfig>,
) -> Result<(Socket, bool), Error> {
    if !model_host_allowed(url) {
        return Err(Error::Blocked);
    }
    let pinned = match url.host_str() {
        Some("localhost" | "127.0.0.1") => Some(std::net::Ipv4Addr::LOCALHOST.into()),
        Some("[::1]") => Some(std::net::Ipv6Addr::LOCALHOST.into()),
        _ => None,
    };
    let direct = pinned.is_some()
        || url.scheme() == "http"
        || match url.host() {
            Some(url::Host::Ipv4(ip)) => model_lan(ip.into()),
            Some(url::Host::Ipv6(ip)) => model_lan(ip.into()),
            Some(url::Host::Domain(host)) => {
                let name = host.trim_end_matches('.');
                !name.contains('.')
                    || [".local", ".lan", ".internal", ".home.arpa"]
                        .iter()
                        .any(|suffix| name.ends_with(suffix))
            }
            None => return Err(Error::Blocked),
        };
    let proxy = if direct {
        None
    } else {
        transport.proxy_for(url).await?
    };
    connect(
        transport,
        url,
        pinned,
        proxy.as_ref(),
        config,
        AddressPolicy::Model,
    )
    .await
}
pub(crate) async fn connect(
    transport: &Transport,
    url: &Url,
    pinned: Option<IpAddr>,
    proxy: Option<&Url>,
    config: Arc<ClientConfig>,
    policy: AddressPolicy,
) -> Result<(Socket, bool), Error> {
    let host = url
        .host_str()
        .ok_or(Error::Blocked)?
        .trim_matches(['[', ']']);
    let port = url.port_or_known_default().ok_or(Error::Blocked)?;
    let https = url.scheme() == "https";

    // Reject loopback, private IP literals, and internal hostnames before connecting or tunneling.
    if !proxy_host_allowed(host, &policy) {
        return Err(Error::Blocked);
    }
    let resolver = match &policy {
        AddressPolicy::Custom(resolver)
            if pinned.is_none()
                && https
                && port == 443
                && matches!(url.host(), Some(url::Host::Domain(_))) =>
        {
            Some(resolver)
        }
        _ => None,
    };
    if let Some(proxy) = proxy.filter(|_| resolver.is_none()) {
        let domain = matches!(url.host(), Some(url::Host::Domain(_)));
        if matches!(policy, AddressPolicy::Model) || (pinned.is_none() && domain) {
            // Send the validated hostname over CONNECT so domain-based proxy rules work
            // and local DNS pollution or TUN Fake-IP answers do not break proxy tunnels.
            // HTTPS still verifies the original hostname's SNI and certificate inside the tunnel.
            let target = match pinned {
                Some(ip) => SocketAddr::new(ip, port).to_string(),
                None if host.contains(':') => format!("[{host}]:{port}"),
                None => format!("{host}:{port}"),
            };
            let attempt = async {
                let socket = tunnel(proxy, &target, config.clone()).await?;
                if https {
                    tls(socket, host, config.clone()).await
                } else {
                    Ok((socket, false))
                }
            };
            return tokio::time::timeout(Duration::from_secs(10), attempt)
                .await
                .map_err(|_| Error::Timeout)?;
        }
    }

    let addresses = if let Some(ip) = pinned {
        if !matches!(policy, AddressPolicy::Model) && !public_address(ip) {
            return Err(Error::Blocked);
        }
        vec![SocketAddr::new(ip, port)]
    } else if let Some(endpoint) = resolver {
        transport.resolve_doh(endpoint, host).await?
    } else {
        let mut answers: Vec<_> = lookup_host((host, port))
            .await
            .map(|records| records.collect())
            .unwrap_or_default();
        if matches!(policy, AddressPolicy::Model) {
            if answers.is_empty() {
                return Err(Error::Dns);
            }
            let lan = answers.iter().all(|addr| model_lan(addr.ip()));
            if !lan
                && !(https
                    && answers
                        .iter()
                        .all(|addr| public_address(addr.ip()) || fake_ip(addr.ip())))
            {
                return Err(Error::AddressRejected);
            }
        } else {
            let domain = matches!(url.host(), Some(url::Host::Domain(_)));
            let allow_fake = proxy.is_none() && https && domain;
            match filter_public_addresses(&mut answers, allow_fake) {
                Err(Error::Dns)
                    if matches!(policy, AddressPolicy::SiteDnsFallback)
                        && domain
                        && https
                        && port == 443 =>
                {
                    answers = fallback::resolve(host, transport, &config).await?;
                }
                Err(Error::Blocked) => return Err(Error::AddressRejected),
                result => result?,
            }
        }
        answers
    };
    let ordered = interleave_addresses(addresses);
    let mut set = JoinSet::new();
    let mut iter = ordered.into_iter();
    if let Some(first) = iter.next() {
        set.spawn(connect_addr(
            first,
            host.to_owned(),
            proxy.cloned(),
            https,
            config.clone(),
        ));
    }
    let mut last = Error::Connection;
    let stagger = tokio::time::sleep(Duration::from_millis(250));
    tokio::pin!(stagger);
    let mut next_pending = iter.next();

    loop {
        if set.is_empty() {
            if let Some(addr) = next_pending.take() {
                set.spawn(connect_addr(
                    addr,
                    host.to_owned(),
                    proxy.cloned(),
                    https,
                    config.clone(),
                ));
                next_pending = iter.next();
                if next_pending.is_some() {
                    stagger
                        .as_mut()
                        .reset(tokio::time::Instant::now() + Duration::from_millis(250));
                }
            } else {
                break;
            }
        }
        tokio::select! {
            biased;
            res = set.join_next() => {
                match res {
                    Some(Ok(Ok(conn))) => return Ok(conn),
                    Some(Ok(Err(err))) => last = err,
                    Some(Err(_)) => last = Error::Network,
                    None => break,
                }
            }
            _ = &mut stagger, if next_pending.is_some() => {
                if let Some(addr) = next_pending.take() {
                    set.spawn(connect_addr(
                        addr,
                        host.to_owned(),
                        proxy.cloned(),
                        https,
                        config.clone(),
                    ));
                    next_pending = iter.next();
                    if next_pending.is_some() {
                        stagger.as_mut().reset(tokio::time::Instant::now() + Duration::from_millis(250));
                    }
                }
            }
        }
    }
    Err(last)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    #[test]
    fn fake_ip_requires_a_local_dns_route() {
        for host in [
            "198.18.0.1",
            "198.19.255.255",
            "::ffff:198.18.1.2",
            "2001:2::4",
            "fdfe:dcba:9876::1",
        ] {
            let addr = SocketAddr::new(host.parse().unwrap(), 443);
            assert!(!public_address(addr.ip()));
            assert!(!proxy_host_allowed(host, &AddressPolicy::AllPublic));
            assert_eq!(
                filter_public_addresses(&mut vec![addr], false),
                Err(Error::Dns)
            );
            assert_eq!(filter_public_addresses(&mut vec![addr], true), Ok(()));
        }
    }

    #[test]
    fn dns_failure_is_distinct_from_forbidden_targets() {
        let addr = |ip: &str| SocketAddr::new(ip.parse().unwrap(), 443);
        for host in ["127.0.0.1", "::1", "::ffff:127.1.2.3", "::", "0.0.0.0"] {
            assert_eq!(
                filter_public_addresses(&mut vec![addr(host)], true),
                Err(Error::Dns)
            );
            assert!(!proxy_host_allowed(host, &AddressPolicy::SiteDnsFallback));
        }
        for host in [
            "10.0.0.1",
            "169.254.169.254",
            "100.64.0.1",
            "::127.0.0.1",
            "64:ff9b::7f00:1",
            "64:ff9b:1::1",
            "2001:db8::1",
            "3fff::1",
            "fc00::1",
        ] {
            assert_eq!(
                filter_public_addresses(&mut vec![addr(host), addr("::1")], true),
                Err(Error::Blocked)
            );
        }
        for host in [
            "localhost.",
            "a.localhost.",
            "a.local.",
            "foo.home.arpa",
            "a.internal",
        ] {
            assert!(!proxy_host_allowed(host, &AddressPolicy::SiteDnsFallback));
        }
        let mut records = vec![
            addr("::1"),
            addr("1.1.1.1"),
            addr("192.168.0.1"),
            addr("8.8.8.8"),
        ];
        filter_public_addresses(&mut records, true).unwrap();
        assert_eq!(records, [addr("1.1.1.1"), addr("8.8.8.8")]);
    }

    #[test]
    fn interleave_alternates_families() {
        let v6a = SocketAddr::new(IpAddr::V6(Ipv6Addr::LOCALHOST), 443);
        let v6b = SocketAddr::new(
            IpAddr::V6(Ipv6Addr::new(0x2001, 0xdb8, 0, 0, 0, 0, 0, 1)),
            443,
        );
        let v4a = SocketAddr::new(IpAddr::V4(Ipv4Addr::new(1, 1, 1, 1)), 443);
        let res = interleave_addresses(vec![v6a, v6b, v4a]);
        assert_eq!(res, vec![v6a, v4a, v6b]);
    }

    #[test]
    fn proxy_host_validation_blocks_local_or_private_targets() {
        assert!(proxy_host_allowed(
            "huangguoai.com",
            &AddressPolicy::AllPublic
        ));
        assert!(!proxy_host_allowed("localhost", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed("foo.local", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed("0.0.0.0", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed("127.0.0.1", &AddressPolicy::AllPublic));
        assert!(!proxy_host_allowed(
            "192.168.1.1",
            &AddressPolicy::AllPublic
        ));
        assert!(proxy_host_allowed("localhost", &AddressPolicy::Model));
    }
}

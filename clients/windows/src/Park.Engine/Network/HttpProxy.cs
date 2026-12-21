using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Text;

namespace Park.Engine.Network;

public sealed class HttpProxy : Park.Native.Bindings.SystemProxyResolver
{
    public static HttpProxy Instance { get; } = new();
    private HttpProxy() { }

    // Keep CONNECT under SiteConnection's control so the origin is still IP-validated.
    internal static Uri? SystemProxy(Uri destination)
    {
        var system = HttpClient.DefaultProxy;
        // Bypass and PAC rules need only the origin. Never pass a signed resource query to PAC.
        var origin = new UriBuilder(destination.Scheme, destination.IdnHost, destination.Port).Uri;
        if (system.IsBypassed(origin)) return null;
        var proxy = system.GetProxy(origin);
        if (proxy is null || proxy == origin) return null;
        if (proxy.Scheme is not ("http" or "https") || proxy.Port <= 0)
            throw new IOException("Unsupported system proxy");
        return proxy;
    }

    public string? Resolve(string origin)
    {
        try { return SystemProxy(new Uri(origin))?.AbsoluteUri ?? string.Empty; }
        catch (Exception) { return null; }
    }

    internal static async Task<Stream> TunnelAsync(Uri address, IPEndPoint target, CancellationToken ct)
    {
        var socket = new Socket(SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
        Stream? stream = null;
        try
        {
            await socket.ConnectAsync(address.IdnHost, address.Port, ct).ConfigureAwait(false);
            stream = new NetworkStream(socket, ownsSocket: true);
            if (address.Scheme == "https")
            {
                var tls = new SslStream(stream);
                stream = tls;
                await tls.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
                    { TargetHost = address.IdnHost }, ct).ConfigureAwait(false);
            }
            var request = $"CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n";
            if (address.UserInfo.Length != 0)
            {
                var auth = Uri.UnescapeDataString(address.UserInfo);
                if (!auth.Contains(':')) auth += ":";
                request += $"Proxy-Authorization: Basic {Convert.ToBase64String(Encoding.UTF8.GetBytes(auth))}\r\n";
            }
            await stream.WriteAsync(Encoding.ASCII.GetBytes(request + "\r\n"), ct).ConfigureAwait(false);
            var reply = new byte[8192];
            for (var i = 0; i < reply.Length; i++)
            {
                await stream.ReadExactlyAsync(reply.AsMemory(i, 1), ct).ConfigureAwait(false);
                if (i < 3 || !reply.AsSpan(i - 3, 4).SequenceEqual("\r\n\r\n"u8)) continue;
                var line = Encoding.ASCII.GetString(reply, 0, Array.IndexOf(reply, (byte)'\r'));
                var fields = line.Split(' ');
                if (fields.Length < 2 || fields[0] is not ("HTTP/1.1" or "HTTP/1.0") || fields[1] != "200")
                    throw new IOException();
                return stream;
            }
            throw new IOException();
        }
        catch
        {
            stream?.Dispose();
            socket.Dispose();
            throw;
        }
    }
}

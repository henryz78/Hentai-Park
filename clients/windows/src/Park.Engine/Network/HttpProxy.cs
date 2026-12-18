using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Text;

namespace Park.Engine.Network;

public static class HttpProxy
{
    public static bool TryParse(string value, out Uri? address)
    {
        var raw = value.Trim();
        if (!raw.Contains("://", StringComparison.Ordinal)) raw = "http://" + raw;
        if (!Uri.TryCreate(raw, UriKind.Absolute, out address) ||
            address.Scheme is not ("http" or "https") || address.HostNameType is not
                (UriHostNameType.Dns or UriHostNameType.IPv4 or UriHostNameType.IPv6) ||
            address.AbsolutePath != "/" || address.Query.Length != 0 || address.Fragment.Length != 0 ||
            !int.TryParse(raw.TrimEnd('/').AsSpan(raw.LastIndexOf(':') + 1), out var port) ||
            port is <= 0 or > 65535 || address.Port != port)
            return false;
        if (address.UserInfo.Length == 0) return true;
        var user = Uri.UnescapeDataString(address.UserInfo.Split(':', 2)[0]);
        return user.Length != 0 && !user.Contains(':') && !Uri.UnescapeDataString(address.UserInfo).Any(char.IsControl);
    }

    // WebView2 arguments must contain only the proxy endpoint, never the user info.
    internal static Uri Endpoint(Uri address) => new UriBuilder(address.Scheme, address.IdnHost, address.Port).Uri;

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

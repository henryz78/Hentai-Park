using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Text;
using Park.Core.Configuration;

namespace Park.Engine.Network;

public sealed class HttpProxy : Park.Native.Bindings.SystemProxyResolver
{
    public static HttpProxy Instance { get; } = new();
    private HttpProxy() { }

    // WebView2 fixes its proxy at environment creation. Use the same snapshot
    // for managed requests and native sessions until the next application start.
    private static string DohFile => Path.Combine(AppPaths.DataRoot, "site-doh");
    public static string SavedDoh()
    {
        try { return File.ReadAllText(DohFile).Trim(); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { return ""; }
    }
    public static bool CustomDoh { get; private set; }
    public static void InitializeDoh()
    {
        var endpoint = SavedDoh();
        CustomDoh = Park.Native.Bindings.ParkFfiMethods.ConfigureSiteDoh(endpoint) && endpoint.Length > 0;
    }
    public static Task SaveDohAsync(string value) => AppPaths.WriteTextAtomicAsync(DohFile, value);

    private static string LocalFile => Path.Combine(AppPaths.DataRoot, "site-proxy");
    private static readonly Lazy<Uri?> Active = new(() => Parse(SavedAddress()));
    internal static Uri? Override => Active.Value;
    public static string SavedAddress()
    {
        try { return File.Exists(LocalFile) ? File.ReadAllText(LocalFile).Trim() : ""; }
        catch (IOException) { return ""; }
        catch (UnauthorizedAccessException) { return ""; }
    }

    public static Uri? Parse(string value)
    {
        if (value.Length == 0) return null;
        var full = value.Contains("://") ? value : "http://" + value;
        var authority = full[(full.IndexOf("://", StringComparison.Ordinal) + 3)..];
        if (authority.EndsWith('/')) authority = authority[..^1];
        var colon = authority.LastIndexOf(':');
        if (colon <= 0 || authority.IndexOfAny(['/', '\\', '@', '?', '#', '%']) >= 0 ||
            authority.Any(c => char.IsControl(c) || char.IsWhiteSpace(c)) ||
            !ushort.TryParse(authority.AsSpan(colon + 1), System.Globalization.NumberStyles.None,
                System.Globalization.CultureInfo.InvariantCulture, out var port) || port == 0 ||
            !Uri.TryCreate(full, UriKind.Absolute, out var uri) ||
            uri.Scheme is not ("http" or "https") || uri.Port != port ||
            uri.HostNameType is not (UriHostNameType.Dns or UriHostNameType.IPv4 or UriHostNameType.IPv6))
            return null;
        return uri;
    }

    public static Task SaveAddressAsync(string value)
    {
        if (value.Length > 0 && Parse(value) is null) throw new ArgumentException(nameof(value));
        _ = Override;
        return AppPaths.WriteTextAtomicAsync(LocalFile, value);
    }

    // Keep CONNECT under SiteConnection's control so the origin is still IP-validated.
    internal static Uri? SystemProxy(Uri destination)
    {
        if (destination.IsLoopback) return null;
        if (Override is { } custom) return custom;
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

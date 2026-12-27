using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using Park.Core.Models;

namespace Park.Engine.Network;

internal static class SiteConnection
{
    internal static async ValueTask<Stream> OpenAsync(SocketsHttpConnectionContext context,
        IPAddress? pinned, bool fallback, Uri? proxy, CancellationToken ct)
    {
        var host = context.DnsEndPoint.Host;
        var port = context.DnsEndPoint.Port;
        var destination = context.InitialRequestMessage.RequestUri!;
        var https = destination.Scheme == "https";
        if (pinned != null)
            return await ConnectAsync([pinned], port, proxy, ct).ConfigureAwait(false);

        if (HttpProxy.CustomDoh && https && port == 443 && PublicAddressValidator.IsRemoteDomain(host))
        {
            var records = await Task.Run(() => Park.Native.Bindings.ParkFfiMethods.ResolveSiteDoh(
                host, HttpProxy.Instance, Park.Native.WindowsTrust.Roots()), ct).WaitAsync(ct).ConfigureAwait(false);
            var validated = PublicAddressValidator.FilterAddresses(host, records.Select(ip => IPAddress.Parse(ip)).ToArray(), false);
            return await ConnectAsync(validated, port, proxy, ct).ConfigureAwait(false);
        }
        IPAddress[] addresses;
        try
        {
            addresses = await PublicAddressValidator.ResolveValidatedAddressesAsync(
                host, https && proxy == null, ct).ConfigureAwait(false);
        }
        catch (SourceError ex) when (fallback && https && port == 443 &&
            ex.Diagnostics.GetValueOrDefault("reason") == "DNS" && PublicAddressValidator.IsRemoteDomain(host))
        {
            addresses = await ResolveFallbackAsync(host.TrimEnd('.'), ct).ConfigureAwait(false);
            if (addresses.Length == 0) throw;
        }
        return await ConnectAsync(addresses, port, proxy, ct).ConfigureAwait(false);
    }

    private static async ValueTask<Stream> ConnectAsync(IPAddress[] addresses, int port, Uri? proxy, CancellationToken ct)
    {
        if (proxy == null)
        {
            var socket = new Socket(SocketType.Stream, ProtocolType.Tcp) { NoDelay = true };
            try
            {
                await socket.ConnectAsync(addresses, port, ct).ConfigureAwait(false);
                return new NetworkStream(socket, ownsSocket: true);
            }
            catch
            {
                socket.Dispose();
                throw;
            }
        }

        // CONNECT carries only the validated IP. The outer handler negotiates
        // origin TLS using the original URI, independently of the proxy TLS.
        for (var i = 0; i < addresses.Length; i++)
        {
            try
            {
                return await HttpProxy.TunnelAsync(proxy, new IPEndPoint(addresses[i], port), ct).ConfigureAwait(false);
            }
            catch (IOException) when (i + 1 < addresses.Length && !ct.IsCancellationRequested) { }
        }
        throw new IOException();
    }

    private static async Task<IPAddress[]> ResolveFallbackAsync(string name, CancellationToken ct)
    {
        if (name.Length > 253 || name.Split('.').Any(label => label.Length is 0 or > 63 ||
            label[0] == '-' || label[^1] == '-' || label.Any(c => !char.IsAsciiLetterOrDigit(c) && c != '-')))
            return [];
        using var limit = CancellationTokenSource.CreateLinkedTokenSource(ct);
        limit.CancelAfter(TimeSpan.FromSeconds(5));
        using var client = new HttpClient(new SocketsHttpHandler
        {
            UseProxy = false, UseCookies = false, AllowAutoRedirect = false,
            // Evaluate the resolver's own bypass rules, keeping its address pinned.
            ConnectCallback = (context, token) => OpenAsync(context, IPAddress.Parse("8.8.8.8"), false,
                HttpProxy.SystemProxy(context.InitialRequestMessage.RequestUri!), token)
        }) { MaxResponseContentBufferSize = 16384 };
        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, $"https://dns.google/resolve?name={name}&type=A");
            request.Headers.Accept.ParseAdd("application/dns-json");
            using var response = await client.SendAsync(request, limit.Token).ConfigureAwait(false);
            if (response.StatusCode != HttpStatusCode.OK) return [];
            var bytes = await response.Content.ReadAsByteArrayAsync(limit.Token).ConfigureAwait(false);
            return ParseAnswer(name, bytes);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return []; }
        catch (Exception ex) when (ex is JsonException or HttpRequestException or InvalidOperationException) { return []; }
    }

    internal static IPAddress[] ParseAnswer(string name, byte[] bytes)
    {
        using var document = JsonDocument.Parse(bytes);
        var root = document.RootElement;
        static bool Type(JsonElement r, int type) => r.TryGetProperty("type", out var t) &&
            t.TryGetInt32(out var actual) && actual == type;
        static string? Field(JsonElement r, string key) => r.TryGetProperty(key, out var value) ? value.GetString() : null;
        if (!root.TryGetProperty("Status", out var status) || !status.TryGetInt32(out var code) || code != 0 ||
            !root.TryGetProperty("TC", out var tc) || tc.ValueKind != JsonValueKind.False ||
            !root.TryGetProperty("Question", out var q) || q.GetArrayLength() != 1 ||
            !Type(q[0], 1) || Field(q[0], "name") != name + "." ||
            !root.TryGetProperty("Answer", out var records)) return [];
        var owner = name + ".";
        for (var depth = 0; depth < 8; depth++)
        {
            var alias = records.EnumerateArray().FirstOrDefault(r => Type(r, 5) && Field(r, "name") == owner);
            if (alias.ValueKind == JsonValueKind.Undefined) break;
            if (Field(alias, "data") is not { Length: > 0 } target) return [];
            owner = target;
        }
        var result = new List<IPAddress>();
        foreach (var r in records.EnumerateArray())
        {
            if (!Type(r, 1) || Field(r, "name") != owner) continue;
            var data = Field(r, "data");
            if (IPAddress.TryParse(data, out var ip) && ip.AddressFamily == AddressFamily.InterNetwork &&
                ip.ToString() == data && PublicAddressValidator.IsAllowedRemoteAddress(ip) && !result.Contains(ip))
                result.Add(ip);
            if (result.Count == 8) break;
        }
        return result.ToArray();
    }
}

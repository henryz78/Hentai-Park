// 封面、缩略图、正文插图及漫画原页共用此管线。先按站点取得真实图片配置，
// 合并页面请求头，再查分区缓存或下载并解密。漫画分条还原在缓存读取之后进行。
using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
// 统一使用桌面数据目录和原子文件写入。
using Park.Core.Configuration;
// 读取站点图片声明、章节页面和解密配置，失败时返回站点错误。
using Park.Core.Models;
// 复用 HTTPS 下载、域范围检查和跨源重定向策略。
using Park.Engine.Network;

namespace Park.Engine.Images;

/// <summary>
/// Image download, AES-CBC decryption, format magic verification, source-partitioned disk cache,
/// and strip-unscrambling helper aligned with SOURCE_API.md.
/// </summary>
public sealed class ImagePipeline
{
    public const int MaxImageBytes = 20 * 1024 * 1024;

    private readonly ParkHttpService _http;
    private readonly Func<SourceManifest, CancellationToken, Task<SourceManifest>> _imageManifest;
    // 只记住本次运行中通过浏览器成功下载并通过格式检查的站点与主机组合。
    private readonly ConcurrentDictionary<(string Site, string Host), bool> _browserHosts = new();
    public Func<SourceManifest, Uri, IReadOnlyDictionary<string, string>, CancellationToken, Task<byte[]>>? BrowserImage { get; set; }
    private readonly SemaphoreSlim _disk = new(1, 1);
    private long _generation;
    private readonly ConcurrentDictionary<string, TaskCompletionSource> _pendingImages = new();

    public ImagePipeline(ParkHttpService http, Func<SourceManifest, CancellationToken, Task<SourceManifest>> imageManifest)
    {
        _http = http;
        _imageManifest = imageManifest;
    }

    public static bool NeedsComicPageTransform(ChapterPage page) =>
        page.Transform is { Type: "unscramble-strips", Segments: > 1 };

    public async Task<byte[]> FetchComicPageAsync(SourceManifest? source, ChapterPage page, CancellationToken ct,
        Func<int, CancellationToken, Task<ChapterPage>>? resolve = null)
    {
        bool lazy = string.IsNullOrWhiteSpace(page.Url);
        if (lazy && (page.Token is null || resolve is null)) throw new InvalidDataException();
        int attempts = lazy ? 2 : 1;
        for (int retry = 0; retry < attempts; retry++)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                var actual = lazy ? await resolve!(retry, ct).ConfigureAwait(false) : page;
                if (!Uri.TryCreate(actual.Url, UriKind.Absolute, out var primary)) throw new InvalidDataException();
                // 解析器可能先返回非标准端口，直接使用本页唯一一次刷新机会，绝不连接该节点。
                if (lazy && retry == 0 && !primary.IsDefaultPort) continue;
                // 静态索引没有完整的声明域，判定匿名访问与读取请求头必须使用同一份实际清单。
                var manifest = source is null ? null : await _imageManifest(source, ct).ConfigureAwait(false);
                var urls = new[] { primary.AbsoluteUri }.Concat(actual.Fallbacks).Distinct(StringComparer.Ordinal).ToArray();
                for (int i = 0; i < urls.Length; i++)
                {
                    ct.ThrowIfCancellationRequested();
                    try
                    {
                        if (!Uri.TryCreate(urls[i], UriKind.Absolute, out var next) || next.Scheme != Uri.UriSchemeHttps || next.UserInfo.Length != 0)
                            throw new SourceError("BLOCKED", "无效的图片地址");
                        bool anonymous = manifest is null || !PublicAddressValidator.HostInDomains(next.IdnHost, manifest.Domains) ||
                            !StringComparer.OrdinalIgnoreCase.Equals(primary.GetLeftPart(UriPartial.Authority), next.GetLeftPart(UriPartial.Authority));
                        var bytes = await FetchConfiguredImageAsync(manifest, urls[i], actual.Headers, ct, anonymous,
                            primaryPage: i == 0).ConfigureAwait(false);
                        return NeedsComicPageTransform(actual)
                            ? await ComicPageImage.PrepareAsync(bytes, actual.Transform!.Segments, ct).ConfigureAwait(false)
                            : bytes;
                    }
                    catch (Exception e) when (i + 1 < urls.Length && Retryable(e) && !ct.IsCancellationRequested) { }
                }
            }
            catch (Exception e) when (retry + 1 < attempts && Retryable(e) && !ct.IsCancellationRequested) { }
        }
        throw new InvalidDataException();
    }

    private static bool Retryable(Exception error) => error is HttpRequestException or IOException or
        SourceError { Code: "NETWORK" or "TIMEOUT" or "HTTP" or "PARSE" };

    public async Task<byte[]> FetchImageBytesAsync(
        SourceManifest? source,
        string url,
        IReadOnlyDictionary<string, string>? extraHeaders = null,
        CancellationToken ct = default, bool anonymous = false, bool refresh = false)
    {
        ct.ThrowIfCancellationRequested();
        var manifest = source is null ? null : await _imageManifest(source, ct).ConfigureAwait(false);
        return await FetchConfiguredImageAsync(manifest, url, extraHeaders, ct, anonymous, refresh: refresh).ConfigureAwait(false);
    }

    // 外部原图可携带清单中明确声明的站点根来源，不带页面参数、凭据或其它请求头。
    // 跨源备用地址始终匿名，不能继承此来源。
    private async Task<byte[]> FetchConfiguredImageAsync(SourceManifest? source, string url,
        IReadOnlyDictionary<string, string>? extraHeaders, CancellationToken ct, bool anonymous, bool primaryPage = false,
        bool refresh = false)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme != Uri.UriSchemeHttps ||
            !uri.IsDefaultPort || uri.UserInfo.Length > 0)
            throw new SourceError("CONFIG", "无效的图片地址");

        ct.ThrowIfCancellationRequested();
        var partition = source?.Key ?? "_public";
        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (!anonymous)
        {
            if (source != null) AddImageHeaders(headers, source.ImageHeaders, source);
            if (extraHeaders != null) AddImageHeaders(headers, extraHeaders, source);
        }
        else if (primaryPage && source != null && source.ImageHeaders.TryGetValue("Referer", out var referer) &&
            Uri.TryCreate(referer, UriKind.Absolute, out var origin) && origin.Scheme == "https" &&
            origin.IsDefaultPort && origin.UserInfo.Length == 0 && referer == origin.GetLeftPart(UriPartial.Authority) + "/" &&
            PublicAddressValidator.HostInDomains(origin.IdnHost, source.Domains))
        {
            headers["referer"] = referer;
        }
        var decryptSpec = source?.ImageDecrypt;
        // 相同地址在不同 Referer 或 Accept 下可能返回不同图片。已有无请求头缓存仍保持原身份。
        var cacheIdentity = $"{partition}|{url}|{decryptSpec?.Type}:{decryptSpec?.Key}:{decryptSpec?.Iv}";
        if (decryptSpec?.Padding is string padding) cacheIdentity += $"|padding={padding}";
        if (decryptSpec?.Bytes is int prefixLength) cacheIdentity += $"|bytes={prefixLength}";
        if (anonymous) cacheIdentity = "anonymous|" + cacheIdentity;
        if (headers.Count > 0)
            cacheIdentity += "|" + JsonSerializer.Serialize(headers.OrderBy(pair => pair.Key, StringComparer.OrdinalIgnoreCase));
        return await FetchCachedAsync(partition, cacheIdentity, async () =>
        {
            var browser = BrowserImage;
            var key = (partition, uri.IdnHost);
            var declared = !anonymous && source != null && browser != null && AllowsBrowserImage(source, uri);
            if (!declared || !_browserHosts.ContainsKey(key))
            {
                try
                {
                    var raw = await _http.DownloadBytesValidatedAsync(uri, headers, MaxImageBytes, ct).ConfigureAwait(false);
                    return ProcessImagePayload(raw, decryptSpec, uri.AbsoluteUri);
                }
                // 拒绝普通 HTTP 或返回非图片时，才按插件声明切换传输。取消、限流和安全错误直接上报。
                catch (SourceError e) when (declared && (e is { Code: "HTTP", Status: 403 } or { Code: "PARSE" }))
                {
                    ct.ThrowIfCancellationRequested();
                }
            }
            var bytes = await browser!(source!, uri, headers, ct).ConfigureAwait(false);
            var decoded = ProcessImagePayload(bytes, decryptSpec, uri.AbsoluteUri);
            _browserHosts.TryAdd(key, true);
            return decoded;
        }, ct, refresh).ConfigureAwait(false);
    }

    // Windows 的临时浏览器只支持声明的同源读取。其余 CDN 继续走不携带站点凭据的原生通道。
    internal static bool AllowsBrowserImage(SourceManifest source, Uri uri) =>
        uri.HostNameType == UriHostNameType.Dns && uri.Fragment.Length == 0 &&
        source.RawManifest["imageNetwork"] is System.Text.Json.Nodes.JsonObject network &&
        network["mode"]?.ToString() == "browser" &&
        network["origin"]?.ToString() == uri.GetLeftPart(UriPartial.Authority) &&
        network["domains"] is System.Text.Json.Nodes.JsonArray domains &&
        PublicAddressValidator.HostInDomains(uri.IdnHost, domains.Select(d => d?.ToString() ?? ""));

    // 图片地址可指向第三方 CDN，只接收图片协议允许的公开请求头，不能转发账号凭据。
    // 页面声明后合并，同名项覆盖默认值。来源头仅可指向原站或声明的图片域。
    private static void AddImageHeaders(Dictionary<string, string> target, IReadOnlyDictionary<string, string> supplied,
        SourceManifest? source)
    {
        foreach (var (key, value) in supplied)
        {
            var name = key.ToLowerInvariant();
            if (name is not ("referer" or "origin" or "accept" or "accept-language" or "user-agent")) continue;
            if (value.Length > 4096 || value.Any(char.IsControl))
                throw new SourceError("CONFIG", "站点设置无效");
            if (name is "referer" or "origin")
            {
                if (source == null || !Uri.TryCreate(value, UriKind.Absolute, out var uri) ||
                    uri.Scheme != Uri.UriSchemeHttps || !uri.IsDefaultPort || uri.UserInfo.Length > 0 ||
                    uri.Fragment.Length > 0 || (name == "origin" && uri.GetLeftPart(UriPartial.Authority) != value))
                    throw new SourceError("CONFIG", "无效的图片地址");
                if (!PublicAddressValidator.HostInDomains(uri.IdnHost, source.Domains) &&
                    !(source.RawManifest["imageNetwork"]?["domains"] is System.Text.Json.Nodes.JsonArray domains &&
                      PublicAddressValidator.HostInDomains(uri.IdnHost, domains.Select(d => d?.ToString() ?? ""))))
                    throw new SourceError("CONFIG", "无效的图片地址");
            }
            target[name] = value;
        }
    }

    internal async Task<byte[]> FetchCachedAsync(string partition, string cacheIdentity, Func<Task<byte[]>> load,
        CancellationToken ct, bool refresh = false)
    {
        var cacheHash = Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(cacheIdentity)));
        var cacheFile = Path.Combine(AppPaths.CacheDir, "images", partition, $"{cacheHash}.img");

        // A concurrent list/detail read waits for the writer, then checks the
        // same file. Each caller keeps its own cancellation and retry policy.
        var writer = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        while (true)
        {
            var current = _pendingImages.GetOrAdd(cacheFile, writer);
            if (ReferenceEquals(current, writer)) break;
            await current.Task.WaitAsync(ct).ConfigureAwait(false);
        }
        try
        {
            return await ReadOrLoadAsync(cacheFile, load, ct, refresh).ConfigureAwait(false);
        }
        finally
        {
            _pendingImages.TryRemove(cacheFile, out _);
            writer.TrySetResult();
        }
    }

    private async Task<byte[]> ReadOrLoadAsync(string cacheFile, Func<Task<byte[]>> load,
        CancellationToken ct, bool refresh)
    {
        long generation;
        await _disk.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            generation = _generation;
            if (!refresh && File.Exists(cacheFile))
            {
                var file = new FileInfo(cacheFile);
                if (!file.Attributes.HasFlag(FileAttributes.ReparsePoint))
                {
                    if (file.Length is > 0 and <= MaxImageBytes)
                    {
                        var cached = await File.ReadAllBytesAsync(cacheFile, ct).ConfigureAwait(false);
                        if (IsSupportedImageMagic(cached)) return cached;
                    }
                    file.Delete();
                }
            }
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            // A removed or unreadable cache entry is a miss, not a failed network load.
            generation = _generation;
        }
        finally { _disk.Release(); }

        var decoded = await load().ConfigureAwait(false);

        await _disk.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (generation == _generation)
                await AppPaths.WriteFileAtomicAsync(cacheFile, decoded, ct).ConfigureAwait(false);
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { throw; }
        catch
        {
            // Disk cache failure never blocks image rendering
        }

        finally { _disk.Release(); }
        return decoded;
    }

    private static IEnumerable<FileInfo> CacheFiles()
    {
        var root = new DirectoryInfo(Path.Combine(AppPaths.CacheDir, "images"));
        if (!root.Exists) yield break;
        if (root.Attributes.HasFlag(FileAttributes.ReparsePoint) || root.Parent!.Attributes.HasFlag(FileAttributes.ReparsePoint))
            throw new IOException();
        foreach (var partition in root.EnumerateDirectories())
        {
            if (partition.Attributes.HasFlag(FileAttributes.ReparsePoint)) continue;
            foreach (var file in partition.EnumerateFiles("*.img"))
            {
                var key = Path.GetFileNameWithoutExtension(file.Name);
                if (key.Length == 64 && key.All(char.IsAsciiHexDigit) && !file.Attributes.HasFlag(FileAttributes.ReparsePoint))
                    yield return file;
            }
        }
    }

    public Task<long> CacheBytesAsync() => Task.Run(() => CacheFiles().Sum(file => file.Length));

    public async Task ClearCacheAsync()
    {
        await _disk.WaitAsync().ConfigureAwait(false);
        try
        {
            _generation++;
            await Task.Run(() =>
            {
                foreach (var file in CacheFiles()) file.Delete();
            }).ConfigureAwait(false);
        }
        finally { _disk.Release(); }
    }

    public static byte[] ProcessImagePayload(byte[] raw, ImageDecryptSpec? decryptSpec, string? imageUrl = null)
    {
        if (IsSupportedImageMagic(raw))
            return raw;

        if (decryptSpec is not null)
        {
            byte[] plain;
            if (string.Equals(decryptSpec.Type, "aes-cbc", StringComparison.OrdinalIgnoreCase))
            {
                var keyBytes = Encoding.UTF8.GetBytes(decryptSpec.Key);
                var ivBytes = Encoding.UTF8.GetBytes(decryptSpec.Iv);
                if (keyBytes.Length is not (16 or 24 or 32) || ivBytes.Length != 16)
                    throw new SourceError("CONFIG", "图片解密配置无效");
                try
                {
                    using var aes = Aes.Create();
                    aes.Key = keyBytes;
                    aes.IV = ivBytes;
                    aes.Mode = CipherMode.CBC;
                    aes.Padding = PaddingMode.PKCS7;
                    using var dec = aes.CreateDecryptor();
                    plain = dec.TransformFinalBlock(raw, 0, raw.Length);
                }
                catch (CryptographicException)
                {
                    throw new SourceError("PARSE", "图片解密失败");
                }
            }
            else if (string.Equals(decryptSpec.Type, "aes-cbc-file", StringComparison.OrdinalIgnoreCase))
            {
                var keyBytes = FilenameMd5(imageUrl);
                try
                {
                    using var aes = Aes.Create();
                    aes.Key = keyBytes;
                    aes.IV = keyBytes;
                    aes.Mode = CipherMode.CBC;
                    aes.Padding = decryptSpec.Padding == "none" ? PaddingMode.None : PaddingMode.PKCS7;
                    using var dec = aes.CreateDecryptor();
                    plain = dec.TransformFinalBlock(raw, 0, raw.Length);
                }
                catch (CryptographicException)
                {
                    throw new SourceError("PARSE", "图片解密失败");
                }
            }
            else if (string.Equals(decryptSpec.Type, "aes-ecb", StringComparison.OrdinalIgnoreCase))
            {
                var keyBytes = Encoding.UTF8.GetBytes(decryptSpec.Key);
                if (keyBytes.Length is not (16 or 24 or 32))
                    throw new SourceError("CONFIG", "图片解密配置无效");
                try
                {
                    using var aes = Aes.Create();
                    aes.Key = keyBytes;
                    aes.Mode = CipherMode.ECB;
                    aes.Padding = decryptSpec.Padding == "none" ? PaddingMode.None : PaddingMode.PKCS7;
                    using var dec = aes.CreateDecryptor();
                    plain = dec.TransformFinalBlock(raw, 0, raw.Length);
                }
                catch (CryptographicException)
                {
                    throw new SourceError("PARSE", "图片解密失败");
                }
            }
            else if (string.Equals(decryptSpec.Type, "xor", StringComparison.OrdinalIgnoreCase))
            {
                var keyBytes = Encoding.UTF8.GetBytes(decryptSpec.Key);
                if (keyBytes.Length is < 1 or > 256 || decryptSpec.Bytes is <= 0 or > MaxImageBytes)
                    throw new SourceError("CONFIG", "图片解密配置无效");
                if (decryptSpec.Bytes is int limit)
                {
                    plain = raw.ToArray();
                    var length = Math.Min(limit, plain.Length);
                    for (var i = 0; i < length; i++)
                        plain[i] ^= keyBytes[i % keyBytes.Length];
                }
                else
                {
                    try
                    {
                        var text = Encoding.UTF8.GetString(raw);
                        var clean = string.Concat(text.Where(c => !char.IsWhiteSpace(c)));
                        if (clean.Length == 0)
                            throw new FormatException();
                        plain = Convert.FromBase64String(clean);
                        for (var i = 0; i < plain.Length; i++)
                            plain[i] ^= keyBytes[i % keyBytes.Length];
                    }
                    catch (FormatException)
                    {
                        throw new SourceError("PARSE", "图片解密失败");
                    }
                }
            }
            else if (string.Equals(decryptSpec.Type, "base-envelope", StringComparison.OrdinalIgnoreCase))
            {
                var parts = Encoding.UTF8.GetString(raw).Trim().Split(':');
                if (parts.Length != 4 || parts[0] != "base" || parts[1].Length == 0 || parts[3].Length == 0)
                    throw new SourceError("PARSE", "图片解密失败");
                try
                {
                    var keyBytes = SHA256.HashData(Encoding.UTF8.GetBytes(parts[1]));
                    var b64 = parts[3].Replace('-', '+').Replace('_', '/').TrimEnd('=');
                    b64 = b64.PadRight(b64.Length + ((4 - b64.Length % 4) % 4), '=');
                    var cipherBytes = Convert.FromBase64String(b64);
                    if (cipherBytes.Length == 0 || cipherBytes.Length % 16 != 0)
                        throw new CryptographicException();
                    using var aes = Aes.Create();
                    aes.Key = keyBytes;
                    aes.Mode = CipherMode.ECB;
                    aes.Padding = PaddingMode.PKCS7;
                    using var dec = aes.CreateDecryptor();
                    plain = dec.TransformFinalBlock(cipherBytes, 0, cipherBytes.Length);
                }
                catch (Exception ex) when (ex is FormatException or CryptographicException)
                {
                    throw new SourceError("PARSE", "图片解密失败");
                }
            }
            else
            {
                throw new SourceError("CONFIG", "图片解密配置无效");
            }

            if (IsSupportedImageMagic(plain))
                return plain;
        }

        throw new SourceError("PARSE", "响应不是有效的图片格式");
    }

    private static byte[] FilenameMd5(string? imageUrl)
    {
        if (string.IsNullOrEmpty(imageUrl) || !Uri.TryCreate(imageUrl, UriKind.Absolute, out var uri))
            throw new SourceError("CONFIG", "图片解密配置无效");
        var name = uri.Segments.Length > 0 && !uri.AbsolutePath.EndsWith('/') ? uri.Segments[^1] : string.Empty;
        var dot = name.IndexOf('.');
        if (dot >= 0) name = name[..dot];
        if (name.Length == 0) throw new SourceError("CONFIG", "图片解密配置无效");
        return MD5.HashData(Encoding.UTF8.GetBytes(name));
    }

    public static bool IsSupportedImageMagic(ReadOnlySpan<byte> bytes)
    {
        if (bytes.Length < 12) return false;
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (bytes[0] == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47) return true;
        // JPEG: FF D8 FF
        if (bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF) return true;
        // GIF: GIF87a / GIF89a
        if (bytes[0] == (byte)'G' && bytes[1] == (byte)'I' && bytes[2] == (byte)'F' && bytes[3] == (byte)'8') return true;
        // WebP: RIFF....WEBP
        if (bytes[0] == (byte)'R' && bytes[1] == (byte)'I' && bytes[2] == (byte)'F' && bytes[3] == (byte)'F' &&
            bytes[8] == (byte)'W' && bytes[9] == (byte)'E' && bytes[10] == (byte)'B' && bytes[11] == (byte)'P') return true;
        // BMP: BM
        if (bytes[0] == (byte)'B' && bytes[1] == (byte)'M') return true;
        // AVIF / HEIF: ....ftyp
        if (bytes[4] == (byte)'f' && bytes[5] == (byte)'t' && bytes[6] == (byte)'y' && bytes[7] == (byte)'p') return true;
        return false;
    }

    /// <summary>
    /// Unscrambles BGRA8 pixel buffer vertically sliced into N reversed horizontal strips (e.g. JMComic unscramble-strips).
    /// </summary>
    public static byte[] UnscrambleBgraStrips(ReadOnlySpan<byte> sourcePixels, int width, int height, int segments)
        => ComicPageImage.Reorder(sourcePixels, width, height, segments, CancellationToken.None);
}

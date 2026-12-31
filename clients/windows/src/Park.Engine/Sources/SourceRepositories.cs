using System.Collections.Concurrent;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Park.Core;
using Park.Core.Configuration;
using Park.Core.Models;

namespace Park.Engine.Sources;

public sealed record RepositoryItem(string Key, string Name, string Version, Uri RepositoryUrl, Uri Url, string? Sha256,
    string? Category = null, string? Type = null, string? Description = null);

public sealed partial class SourceManager
{
    private sealed record Registration(RepositoryItem Item, string Digest, bool Removed, JsonObject? Manifest = null);
    private readonly SemaphoreSlim _installation = new(1, 1);
    private bool _registryDamaged;
    private readonly List<Registration> _conflictingRegistrations = [];
    private readonly ConcurrentDictionary<string, Registration> _installed = new(StringComparer.Ordinal);
    private static string RegistryPath => Path.Combine(AppPaths.InstalledSourcesDir, "repositories.json");
    private static string ScriptFile(string digest) => Path.Combine(AppPaths.InstalledSourcesDir, digest + ".js");

    private static bool ValidUrl(Uri uri) => uri.IsAbsoluteUri && uri.Scheme == Uri.UriSchemeHttps &&
        uri.Port == 443 && uri.UserInfo.Length == 0 && uri.Fragment.Length == 0 && uri.HostNameType == UriHostNameType.Dns;

    private static readonly Uri[] OfficialIndexes = PublicContract.OfficialChannels
        .Select(channel => new Uri($"{PublicContract.OfficialRepositoryBase}/{channel}/index.json")).ToArray();

    private static bool Official(RepositoryItem item)
    {
        if (!OfficialIndexes.Contains(item.RepositoryUrl) ||
            item.Sha256 is not { Length: 64 } digest || !digest.All(Uri.IsHexDigit)) return false;
        var prefix = PublicContract.OfficialRepositoryBase + "/";
        var url = item.Url.AbsoluteUri;
        return url.StartsWith(prefix, StringComparison.Ordinal) &&
            url.Length >= prefix.Length + 40 && url.Substring(prefix.Length, 40).All(Uri.IsHexDigit) &&
            url[(prefix.Length + 40)..] == $"/assets/sources/{item.Key}.js";
    }

    public async Task<(List<RepositoryItem> Items, bool Incomplete)> OfficialUpdatesAsync(CancellationToken ct)
    {
        var entries = new List<RepositoryItem>();
        var incomplete = false;
        foreach (var index in OfficialIndexes)
        {
            try
            {
                var rows = await CheckRepositoryAsync(index, ct);
                entries.AddRange(rows.Where(item => GetSource(item.Key)?.IsBuiltIn == true));
            }
            catch when (!ct.IsCancellationRequested) { incomplete = true; }
        }
        var groups = entries.GroupBy(e => e.Key).ToArray();
        return (groups.Where(g => g.Count() == 1).Select(g => g.Single()).ToList(),
            incomplete || groups.Any(g => g.Count() > 1));
    }

    internal static IReadOnlyList<RepositoryItem> ParseRepository(Uri index, byte[] data)
    {
        if (!ValidUrl(index)) throw new InvalidDataException();
        using var doc = JsonDocument.Parse(data);
        var official = OfficialIndexes.Contains(index);
        if (official && doc.RootElement.GetProperty("apiVersion").GetInt32() != PublicContract.ApiVersion)
            throw new InvalidDataException();
        var rows = doc.RootElement.GetProperty("sources");
        if (rows.GetArrayLength() > 512) throw new InvalidDataException();
        var results = new List<RepositoryItem>();
        var keys = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var row in rows.EnumerateArray())
        {
            var key = row.GetProperty("key").GetString() ?? "";
            var version = row.GetProperty("version").GetString() ?? "";
            var name = row.TryGetProperty("name", out var label) ? label.GetString() : key;
            var digest = row.TryGetProperty("sha256", out var hash) ? hash.GetString() : null;
            var minApp = row.TryGetProperty("minAppVersion", out var minEl) ? minEl.GetString() : null;
            var maxApp = row.TryGetProperty("maxAppVersion", out var maxEl) ? maxEl.GetString() : null;
            var category = row.TryGetProperty("category", out var cat) && cat.ValueKind == JsonValueKind.String ? cat.GetString() : null;
            var type = row.TryGetProperty("type", out var kind) && kind.ValueKind == JsonValueKind.String ? kind.GetString() : null;
            var summary = row.TryGetProperty("description", out var desc) && desc.ValueKind == JsonValueKind.String ? desc.GetString() : null;
            var href = row.TryGetProperty("file", out var file) ? file.GetString() : row.GetProperty("url").GetString();
            if (official && href != null && href.StartsWith(PublicContract.LegacyOfficialRepositoryBase + "/", StringComparison.Ordinal))
                href = PublicContract.OfficialRepositoryBase + href[PublicContract.LegacyOfficialRepositoryBase.Length..];
            if (!Regex.IsMatch(key, @"\A[A-Za-z0-9_-]{1,64}\z") || !keys.Add(key) ||
                !Version.TryParse(version, out _) || minApp is null || !Version.TryParse(minApp, out var minimum) ||
                (maxApp is not null && (!Version.TryParse(maxApp, out var maximum) || maximum <= minimum)) ||
                string.IsNullOrWhiteSpace(href) ||
                !Uri.TryCreate(index, href, out var url) || !ValidUrl(url) ||
                !string.Equals(index.IdnHost, url.IdnHost, StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException();
            var item = new RepositoryItem(key, name ?? key, version, index, url, digest, category, type, summary);
            static bool Flag(JsonElement row, string key) => row.TryGetProperty(key, out var flag) && flag.GetBoolean();
            if (official && (!Official(item) || row.GetProperty("apiVersion").GetInt32() != PublicContract.ApiVersion ||
                Flag(row, "rankingOnly") || Flag(row, "metadataOnly") != index.AbsolutePath.EndsWith("/metadata/index.json") ||
                Flag(row, "reverseSearchOnly") != index.AbsolutePath.EndsWith("/reverse-search/index.json")))
                throw new InvalidDataException();
            if (minimum > Version.Parse(PublicContract.AppVersion) ||
                (maxApp is not null && Version.Parse(PublicContract.AppVersion) >= Version.Parse(maxApp)))
            {
                if (official) continue;
                throw new InvalidDataException();
            }
            results.Add(item);
        }
        return results;
    }

    public async Task<IReadOnlyList<RepositoryItem>> CheckRepositoryAsync(Uri index, CancellationToken ct)
    {
        if (!ValidUrl(index)) throw new InvalidDataException();
        var bytes = await _http.DownloadBytesValidatedAsync(index, null, 2 << 20, ct, followRedirects: false);
        return ParseRepository(index, bytes).Where(CanInstall).ToList();
    }

    // Cookie files share a case-insensitive namespace, even for removed registrations.
    private bool HasKeyAlias(string key) =>
        _conflictingRegistrations.Any(entry => StringComparer.OrdinalIgnoreCase.Equals(entry.Item.Key, key)) ||
        _records.Keys.Concat(_installed.Keys).Any(existing =>
            existing != key && StringComparer.OrdinalIgnoreCase.Equals(existing, key));

    private bool CanInstall(RepositoryItem item)
    {
        if (HasKeyAlias(item.Key)) return false;
        if (_records.TryGetValue(item.Key, out var rec) && rec.IsBuiltIn)
            return Official(item) && Version.TryParse(rec.Manifest.Version, out var current) &&
                Version.Parse(item.Version) > current;
        if (!_installed.TryGetValue(item.Key, out var previous)) return true;
        if (Official(previous.Item) != Official(item)) return false;
        return previous.Item.RepositoryUrl == item.RepositoryUrl &&
            (Version.Parse(item.Version) > Version.Parse(previous.Item.Version) ||
                item.Version == previous.Item.Version && (previous.Removed || !_records.ContainsKey(item.Key)));
    }

    public IReadOnlyList<Uri> RepositoryUrls => _installed.Values.Where(x => !x.Removed && !Official(x.Item))
        .Select(x => x.Item.RepositoryUrl).Distinct().ToList();

    public bool IsRegistered(string key) => _installed.TryGetValue(key, out var entry) && !entry.Removed;

    private async Task LoadRepositoriesAsync(CancellationToken ct)
    {
        Directory.CreateDirectory(AppPaths.InstalledSourcesDir);
        if (!File.Exists(RegistryPath)) return;
        Registration[]? entries;
        try { entries = JsonSerializer.Deserialize<Registration[]>(await File.ReadAllTextAsync(RegistryPath, ct)); }
        catch (JsonException) { _registryDamaged = true; return; }
        if (entries == null) { _registryDamaged = true; return; }
        // Never choose the first of two ambiguous registrations based on file order.
        var ambiguous = entries.Select(e => e?.Item?.Key).OfType<string>()
            .GroupBy(key => key, StringComparer.OrdinalIgnoreCase)
            .Where(group => group.Count() > 1)
            .Select(group => group.Key).ToHashSet(StringComparer.OrdinalIgnoreCase);
        var migrated = false;
        for (var i = 0; i < entries.Length; i++)
        {
            var entry = entries[i];
            if (entry == null) { _registryDamaged = true; continue; }
            var item = entry.Item;
            if (item == null || entry.Digest == null || item.Key == null || item.RepositoryUrl == null || item.Url == null ||
                !Regex.IsMatch(entry.Digest, @"\A[a-f0-9]{64}\z") ||
                !Regex.IsMatch(item.Key, @"\A[A-Za-z0-9_-]{1,64}\z") ||
                !ValidUrl(item.RepositoryUrl) || !ValidUrl(item.Url) || !Version.TryParse(item.Version, out _))
            { _registryDamaged = true; continue; }
            if (ambiguous.Contains(item.Key) || HasKeyAlias(item.Key))
            {
                // Keep the records on disk without activating either conflicting script.
                _conflictingRegistrations.Add(entry);
                continue;
            }
            // Bundled scripts stay authoritative unless the overlay is a newer pinned official asset.
            if (_records.ContainsKey(item.Key) && !CanInstall(item)) continue;
            if (Official(item) && !entry.Digest.Equals(item.Sha256, StringComparison.OrdinalIgnoreCase)) continue;
            _installed[item.Key] = entry;
            if (entry.Removed) continue;
            var path = ScriptFile(entry.Digest);
            if (!File.Exists(path)) continue;
            var bytes = await File.ReadAllBytesAsync(path, ct);
            if (Convert.ToHexStringLower(SHA256.HashData(bytes)) != entry.Digest) continue;
            SourceManifest manifest;
            try
            {
                if (entry.Manifest == null)
                {
                    // An older registration only saved the digest. Inspect the matching local file once.
                    var probe = await _js.ProbeScriptAsync(new UTF8Encoding(false, true).GetString(bytes),
                        HostWindowHandle != 0 ? HostWindowHandle : (nint)(-3), ct);
                    manifest = probe.Manifest;
                }
                else manifest = SourceManifest.FromJson(entry.Manifest);
                ValidateInstalledManifest(item, manifest);
            }
            catch (Exception) when (!ct.IsCancellationRequested)
            {
                // Preserve ownership; the same repository can offer a compatible replacement.
                continue;
            }
            if (entry.Manifest == null)
            {
                entries[i] = entry with { Manifest = manifest.RawManifest };
                _installed[item.Key] = entries[i];
                migrated = true;
            }
            _records[item.Key] = new InstalledSourceRecord {
                Key=item.Key, ScriptPath=path, ScriptSha256=entry.Digest, Enabled=GetSavedEnabledState(item.Key),
                Manifest=manifest, IsBuiltIn=Official(item),
                ReverseSearchCategory=GetSource(item.Key)?.ReverseSearchCategory ?? "general"
            };
        }
        if (migrated && !_registryDamaged)
            await AppPaths.WriteTextAtomicAsync(RegistryPath, JsonSerializer.Serialize(entries), ct);
    }

    private static void ValidateInstalledManifest(RepositoryItem item, SourceManifest manifest)
    {
        if (manifest.Key != item.Key || manifest.Version != item.Version ||
            manifest.RawManifest["apiVersion"] is not JsonValue api || !api.TryGetValue<int>(out var version) ||
            version != PublicContract.ApiVersion || !Version.TryParse(manifest.MinAppVersion, out var minimum) ||
            minimum > Version.Parse(PublicContract.AppVersion) ||
            manifest.MaxAppVersion is not null &&
            (!Version.TryParse(manifest.MaxAppVersion, out var maximum) || maximum <= minimum ||
             Version.Parse(PublicContract.AppVersion) >= maximum))
            throw new InvalidDataException();
    }

    private async Task RegisterAsync(Registration entry)
    {
        if (_registryDamaged) throw new InvalidDataException();
        var entries = _installed.Values.Where(x => x.Item.Key != entry.Item.Key)
            .Concat(_conflictingRegistrations).Append(entry);
        await AppPaths.WriteTextAtomicAsync(RegistryPath, JsonSerializer.Serialize(entries));
        _installed[entry.Item.Key] = entry;
    }

    public async Task InstallAsync(RepositoryItem item, CancellationToken ct)
    {
        await _installation.WaitAsync(ct);
        try
        {
            if (_registryDamaged || !CanInstall(item) || !ValidUrl(item.RepositoryUrl) || !ValidUrl(item.Url) ||
                !string.Equals(item.RepositoryUrl.IdnHost, item.Url.IdnHost, StringComparison.OrdinalIgnoreCase))
                throw new InvalidOperationException();
            _installed.TryGetValue(item.Key, out var previous);
            var bytes = await _http.DownloadBytesValidatedAsync(item.Url, null, 4 << 20, ct, followRedirects: false);
            var digest = Convert.ToHexStringLower(SHA256.HashData(bytes));
            if (item.Sha256 != null && !digest.Equals(item.Sha256, StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException();
            var code = new UTF8Encoding(false, true).GetString(bytes);
            var probe = await _js.ProbeScriptAsync(code, HostWindowHandle, ct);
            if (probe.Key != item.Key) throw new InvalidDataException();
            ValidateInstalledManifest(item, probe.Manifest);
            var path = ScriptFile(digest);
            await AppPaths.WriteTextAtomicAsync(path, code, ct);
            await _js.DisposeRuntimeAsync(item.Key);
            await RegisterAsync(new(item, digest, false, probe.Manifest.RawManifest));
            _records[item.Key] = new InstalledSourceRecord {
                Key=item.Key, ScriptPath=path, ScriptSha256=digest, Enabled=GetSavedEnabledState(item.Key), Manifest=probe.Manifest,
                IsBuiltIn=Official(item), ReverseSearchCategory=GetSource(item.Key)?.ReverseSearchCategory ?? "general"
            };
            ApplyCategory(_records[item.Key]);
            if (previous != null) DeleteUnusedScript(previous.Digest);
            SourcesChanged?.Invoke();
        }
        finally { _installation.Release(); }
    }

    private void DeleteUnusedScript(string digest)
    {
        if (_installed.Values.Concat(_conflictingRegistrations).Any(x => !x.Removed && x.Digest == digest)) return;
        try { File.Delete(ScriptFile(digest)); }
        catch (IOException) { /* A running reader can still hold the old file. */ }
        catch (UnauthorizedAccessException) { }
    }

    public async Task UninstallAsync(string key)
    {
        await _installation.WaitAsync();
        try
        {
            if (!_installed.TryGetValue(key, out var registration) || GetSource(key)?.IsBuiltIn != false) return;
            await _js.DisposeRuntimeAsync(key);
            // Keep origin ownership while local state still belongs to this source.
            await RegisterAsync(registration with { Removed=true, Manifest=null });
            _records.TryRemove(key, out _);
            _probeManifests.TryRemove(key, out _);
            DeleteUnusedScript(registration.Digest);
            SourcesChanged?.Invoke();
        }
        finally { _installation.Release(); }
    }

    private void ApplyCategory(InstalledSourceRecord source)
    {
        source.DeclaredCategory ??= source.Manifest.Category;
        source.CategoryOverride = _sourceSettings.TryGetValue(source.Key, out var settings) &&
            settings["__categoryOverride"]?.GetValue<string>() is { Length: > 0 } category ? category : null;
        source.Manifest = source.Manifest with { Category = source.CategoryOverride ?? source.DeclaredCategory };
    }

    public async Task SetCategoryAsync(string key, string? category)
    {
        if (!_records.TryGetValue(key, out var source) || source.CategoryOverride == category) return;
        var change = new System.Text.Json.Nodes.JsonObject { ["__categoryOverride"] = category };
        await SaveSourceFieldsAsync(key, change, null, updateCache:true);
        ApplyCategory(source);
        SourcesChanged?.Invoke();
    }
}

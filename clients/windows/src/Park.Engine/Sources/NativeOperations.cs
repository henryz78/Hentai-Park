using System.Security.Cryptography;
using System.Text.Json;
using Park.Core;
using Park.Core.Configuration;
using Park.Engine.Network;
using Park.Native.Bindings;

namespace Park.Engine.Sources;

public sealed partial class SourceManager
{
    private sealed class ScriptAsset(string file, byte[] script) : BundledScripts
    {
        public byte[]? Asset(string name) => name == file ? script : null;
    }

    // The native host gets one verified plugin in a partition scoped to its digest.
    // Never copy browser cookies, unrelated plugins or account data into that partition.
    public async Task<T> NativeOperationAsync<T>(string source, Func<SourceService, Request, T> operation, CancellationToken token)
    {
        var record = RequireSource(source);
        var digest = record.ScriptSha256;
        using var cancelled = CancellationTokenSource.CreateLinkedTokenSource(token);
        void Changed()
        {
            if (GetSource(source) != record || !record.Enabled || record.ScriptSha256 != digest)
                cancelled.Cancel();
        }
        SourcesChanged += Changed;
        try
        {
            return await Task.Run(() =>
            {
                Changed();
                cancelled.Token.ThrowIfCancellationRequested();
                var bytes = File.ReadAllBytes(record.ScriptPath);
                var hash = Convert.ToHexStringLower(SHA256.HashData(bytes));
                if (!string.Equals(hash, digest, StringComparison.OrdinalIgnoreCase)) throw new InvalidDataException();
                var manifest = record.Manifest;
                var file = source + ".js";
                string index = JsonSerializer.Serialize(new
                {
                    apiVersion = PublicContract.ApiVersion,
                    sources = new[] { new { key = source, file, version = manifest.Version, apiVersion = PublicContract.ApiVersion,
                        minAppVersion = manifest.MinAppVersion, maxAppVersion = manifest.MaxAppVersion } }
                });
                var root = Path.Combine(AppPaths.CacheDir, "native-plugins", hash);
                Directory.CreateDirectory(Path.Combine(root, "park"));
                using var request = new Request();
                using var hook = cancelled.Token.Register(request.Cancel);
                using var service = new SourceService(root, AppPaths.CacheDir,
                    File.ReadAllText(Path.Combine(AppPaths.AssetsRoot, "runtime", "polyfills.js")),
                    HttpProxy.Instance, Park.Native.WindowsTrust.Roots());
                service.SetSiteDnsFallback(AppSettings.Instance.SiteDnsFallback);
                service.SetAppVersion(PublicContract.AppVersion);
                service.LoadBundledPlugins(index, new ScriptAsset(file, bytes), request);
                cancelled.Token.ThrowIfCancellationRequested();
                return operation(service, request);
            }, cancelled.Token).ConfigureAwait(false);
        }
        finally { SourcesChanged -= Changed; }
    }
}

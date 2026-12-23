using Park.Native.Bindings;

namespace Park.App.Services;

public sealed class TavernModelService(SourceService? service)
{
    private readonly SourceService? _service = service;

    public bool IsAvailable => _service is not null;

    public Task<string[]> ModelsAsync(string endpoint, string key, CancellationToken ct = default) =>
        Task.Run(() =>
        {
            ct.ThrowIfCancellationRequested();
            var service = _service ?? throw new InvalidOperationException("model_service_unavailable");
            using var request = new Request();
            using var registration = ct.Register(request.Cancel);
            ct.ThrowIfCancellationRequested();
            return service.TavernModels(endpoint, key, request);
        }, ct);

    public Task GenerateAsync(string endpoint, string model, string key, string messages,
        double temperature, uint maxTokens, Action<string> delta, CancellationToken ct = default) =>
        Task.Run(() =>
        {
            ct.ThrowIfCancellationRequested();
            var service = _service ?? throw new InvalidOperationException("model_service_unavailable");
            using var request = new Request();
            using var registration = ct.Register(request.Cancel);
            ct.ThrowIfCancellationRequested();
            service.GenerateTavern(endpoint, model, key, messages, temperature, maxTokens, request,
                new Callback(delta));
        }, ct);

    private sealed class Callback(Action<string> delta) : TavernOutput
    {
        public void Delta(string text) => delta(text);
    }
}

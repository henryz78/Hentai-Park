using Microsoft.Web.WebView2.Core;

namespace Park.Engine.Network;

public static class PrivateBrowser
{
    // WebView2 不提供创建取消接口。调用方离开后，迟到的控制器仍须在原窗口线程关闭。
    public static async Task<CoreWebView2Controller> CreateAsync(CoreWebView2Environment env,
        nint parent, CoreWebView2ControllerOptions options, CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        var pending = env.CreateCoreWebView2ControllerAsync(parent, options);
        try { return await pending.WaitAsync(TimeSpan.FromSeconds(15), token); }
        catch (Exception error) when (error is TimeoutException or OperationCanceledException)
        {
            _ = CloseLateAsync(pending);
            throw;
        }
    }

    public static async Task<CoreWebView2CompositionController> CreateCompositionAsync(
        CoreWebView2Environment env, nint parent, CoreWebView2ControllerOptions options,
        CancellationToken token)
    {
        token.ThrowIfCancellationRequested();
        var pending = env.CreateCoreWebView2CompositionControllerAsync(parent, options);
        try { return await pending.WaitAsync(TimeSpan.FromSeconds(15), token); }
        catch (Exception error) when (error is TimeoutException or OperationCanceledException)
        {
            _ = CloseLateCompositionAsync(pending);
            throw;
        }
    }

    private static async Task CloseLateAsync(Task<CoreWebView2Controller> pending)
    {
        try { (await pending).Close(); }
        catch (Exception) { /* 控制器创建失败或宿主已经退出。 */ }
    }

    private static async Task CloseLateCompositionAsync(Task<CoreWebView2CompositionController> pending)
    {
        try { (await pending).Close(); }
        catch (Exception) { /* 控制器创建失败或宿主已经退出。 */ }
    }
}

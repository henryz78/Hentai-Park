using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml.Automation;
using Park.App.Interop;
using Park.App.Shell;
using Park.App.Theme;
using Park.Core.Localization;
using Windows.System;

namespace Park.App.Views;

internal sealed class ReaderSurface : Grid
{
    internal Action? RefreshLabels { get; set; }
    internal Microsoft.Win32.SafeHandles.SafeFileHandle? DisplayRequest { get; set; }

    internal static bool AcceptsShortcut(MainWindow window, KeyRoutedEventArgs args, bool allowShiftSpace = false)
    {
        if (args.Handled || window.IsGated || !window.IsActiveWindow) return false;
        foreach (var modifier in new[] { VirtualKey.Menu, VirtualKey.Control, VirtualKey.Shift, VirtualKey.LeftWindows, VirtualKey.RightWindows })
        {
            if (!Microsoft.UI.Input.InputKeyboardSource.GetKeyStateForCurrentThread(modifier)
                    .HasFlag(Windows.UI.Core.CoreVirtualKeyStates.Down)) continue;
            if (allowShiftSpace && modifier == VirtualKey.Shift && args.Key == VirtualKey.Space) continue;
            return false;
        }
        return AcceptsOrigin(args.OriginalSource as DependencyObject, args.Key);
    }

    internal static bool AcceptsOrigin(DependencyObject? origin, VirtualKey key)
    {
        // Window commands stay available after using the toolbar. Text edits and
        // popups always get first refusal, especially when Escape dismisses them.
        bool windowCommand = key is VirtualKey.F11 or VirtualKey.Escape;
        for (var node = origin; node != null; node = VisualTreeHelper.GetParent(node))
        {
            if (node is TextBox or RichEditBox or PasswordBox or NumberBox or ComboBox
                or FlyoutPresenter or MenuFlyoutPresenter or ContentDialog) return false;
            if (!windowCommand && node is (Slider or ListViewBase or Microsoft.UI.Xaml.Controls.Primitives.ButtonBase))
                return false;
        }
        return true;
    }

    internal static bool HandleFullScreen(Window window, VirtualKey key, bool repeat)
    {
        if (key != VirtualKey.F11 && !(key == VirtualKey.Escape &&
            window.AppWindow.Presenter.Kind == AppWindowPresenterKind.FullScreen)) return false;
        if (!repeat) NativeWindowHelper.ToggleFullScreen(window);
        return true;
    }

    internal static Action BindFullScreenButton(Window window, Button button)
    {
        var appWindow = window.AppWindow;
        void Update()
        {
            bool full = appWindow.Presenter.Kind == AppWindowPresenterKind.FullScreen;
            var label = L.Tr(full ? "退出全屏" : "全屏");
            string glyph = full ? "\uE73F" : "\uE740";
            if (button.Content is FontIcon icon) icon.Glyph = glyph;
            else if (button.Content is StackPanel panel)
            {
                ParkKit.SetTonalButtonLabel(button, label);
                if (panel.Children.OfType<FontIcon>().FirstOrDefault() is { } leading) leading.Glyph = glyph;
            }
            AutomationProperties.SetName(button, label);
            AutomationProperties.SetAcceleratorKey(button, full ? "Esc" : "F11");
            ToolTipService.SetToolTip(button, label + (full ? " (Esc)" : " (F11)"));
        }
        void OnChanged(AppWindow sender, AppWindowChangedEventArgs args)
        {
            if (args.DidPresenterChange && button.IsLoaded) Update();
        }
        button.Loaded += (_, _) => { appWindow.Changed += OnChanged; Update(); };
        button.Unloaded += (_, _) => appWindow.Changed -= OnChanged;
        return Update;
    }
}

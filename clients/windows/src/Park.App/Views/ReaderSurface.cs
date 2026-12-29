using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Park.App.Shell;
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
        for (var node = args.OriginalSource as DependencyObject; node != null; node = VisualTreeHelper.GetParent(node))
            if (node is TextBox or RichEditBox or PasswordBox or NumberBox or ComboBox or Slider or ListViewBase
                or Microsoft.UI.Xaml.Controls.Primitives.ButtonBase or MenuFlyoutPresenter or ContentDialog) return false;
        return true;
    }
}

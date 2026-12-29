using System.Collections.Concurrent;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Park.App.Controls;
using Park.App.Services;
using Park.App.Theme;
using Park.Core.Configuration;
using Park.Core.Localization;
using Park.Core.Models;

namespace Park.App.Views;

internal static class DiscoveryFeed
{
    private sealed class DiscoveryFeedSession
    {
        public required string ContextKey { get; init; }
        public string? FeedKey { get; init; }
        public List<WorkItem> Items { get; } = [];
        public HashSet<string> SeenUids { get; } = new(StringComparer.Ordinal);
        public HashSet<string> SeenCursors { get; } = new(StringComparer.Ordinal);
        public int FirstBatchSize { get; set; }
        public double LockedAspect { get; set; } = CoverLayoutHelper.PortraitAspect;
        public long Revision { get; private set; }
        public long UpdatedAt { get; set; }
        public int NextPage { get; set; } = 1;
        public string? Cursor { get; set; }
        public bool HasNext { get; set; } = true;
        public bool Initialized { get; set; }
        public int EmptyPages { get; set; }
        public bool AutoPaused { get; set; }
        public Exception? LastError { get; set; }

        public void Reset()
        {
            Revision++;
            Items.Clear();
            SeenUids.Clear();
            SeenCursors.Clear();
            FirstBatchSize = 0;
            NextPage = 1;
            Cursor = null;
            HasNext = true;
            Initialized = false;
            AutoPaused = false;
            EmptyPages = 0;
            LastError = null;
        }
    }

    private static readonly ConcurrentDictionary<string, DiscoveryFeedSession> Sessions = new(StringComparer.Ordinal);
    private static readonly SemaphoreSlim ShelfLoadGate = new(3, 3);
    private static bool _hooksAttached;

    private static void EnsureHooks()
    {
        if (_hooksAttached) return;
        _hooksAttached = true;
        AppSettings.Instance.Changed += (_, key) =>
        {
            if (key is "dataSavingMode" or "homeDimension" or "homeMedia" or "incognito")
                InvalidateAll();
        };
        AppHost.Instance.Sources.SourcesChanged += InvalidateAll;
    }

    internal static void InvalidateAll() => Sessions.Clear();

    internal static void InvalidateSource(string sourceKey) => Sessions.TryRemove(sourceKey, out _);

    private static string BuildContextKey(string sourceKey)
    {
        try
        {
            return AppHost.Instance.Sources.SubscriptionContext(sourceKey);
        }
        catch
        {
            return Guid.NewGuid().ToString();
        }
    }

    private static DiscoveryFeedSession GetOrCreateSession(string sourceKey, double defaultAspect)
    {
        EnsureHooks();
        var feed = AppHost.Instance.Sources.GetSource(sourceKey)?.Manifest.OpeningFeed(AppSettings.Instance.HomePreferLatest);
        if (AppSettings.Instance.Incognito)
            return new DiscoveryFeedSession { ContextKey = string.Empty, FeedKey = feed, LockedAspect = defaultAspect };
        var ctx = BuildContextKey(sourceKey);
        return Sessions.AddOrUpdate(
            sourceKey,
            _ => new DiscoveryFeedSession { ContextKey = ctx, FeedKey = feed, LockedAspect = defaultAspect },
            (_, existing) => existing.ContextKey == ctx && existing.FeedKey == feed &&
                (!existing.Initialized || Environment.TickCount64 - existing.UpdatedAt < 900_000)
                ? existing
                : new DiscoveryFeedSession { ContextKey = ctx, FeedKey = feed, LockedAspect = defaultAspect });
    }

    internal static FrameworkElement Create(
        string source,
        WorkNavigationCallbacks actions,
        DiscoveryTitles titles,
        List<Action> reload,
        Action? onEnterSite = null)
    {
        var rec = AppHost.Instance.Sources.GetSource(source);
        var manifest = rec?.Manifest;
        var isLive = manifest?.Category == "live";
        var defaultAspect = CoverLayoutHelper.DefaultAspect(manifest?.Type, manifest?.Category);
        var session = GetOrCreateSession(source, defaultAspect);

        var shelf = new Grid
        {
            HorizontalAlignment = HorizontalAlignment.Stretch,
            MinHeight = CoverLayoutHelper.EstimatedShelfHeight(
                CoverLayoutHelper.ComputeShelfCardWidth(1120, session.LockedAspect),
                session.LockedAspect,
                isLive),
        };

        var scroller = new HorizontalShelfScroller(allowPlainWheelHorizontal: false, showScrollBar: false);
        var cardRow = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 14,
            Padding = new Thickness(0, 2, 0, 10),
        };
        var tailHost = new Grid
        {
            Width = 112,
            VerticalAlignment = VerticalAlignment.Center,
            Padding = new Thickness(8, 12, 8, 12),
        };
        scroller.ShelfContent = cardRow;

        var renderedUids = new HashSet<string>(StringComparer.Ordinal);
        CancellationTokenSource? pending = null;
        bool visible = false;
        bool hasCachedCards = false;
        int autoFillsSinceScroll = 0;
        double lastUserOffset = -1;
        ScrollViewer? pageScroll = null;

        double CurrentCardWidth()
        {
            var w = shelf.ActualWidth > 160 ? shelf.ActualWidth : 1120;
            var width = CoverLayoutHelper.ComputeShelfCardWidth(w, session.LockedAspect);
            if (manifest?.Type == "voice") width = Math.Max(248, width);
            var height = pageScroll?.ActualHeight ?? 0;
            if (shelf.XamlRoot is { } root && root.Size.Width > root.Size.Height)
                width = CoverLayoutHelper.FitShelfWidth(width, session.LockedAspect,
                    height > 0 ? height : root.Size.Height, manifest?.Type, isLive);
            return width;
        }

        void ResizeCards()
        {
            var cw = CurrentCardWidth();
            foreach (var child in cardRow.Children)
            {
                if (child is Button btn && !ReferenceEquals(btn, tailHost))
                    btn.Width = cw;
            }
            // Text covers and compact audio rows measure their own height once populated.
            var est = manifest?.Type is "voice" or "novel" ? 0 :
                CoverLayoutHelper.EstimatedShelfHeight(cw, session.LockedAspect, isLive);
            if (Math.Abs(shelf.MinHeight - est) > 4) shelf.MinHeight = est;
        }

        void UpdateTail()
        {
            tailHost.Children.Clear();
            if (hasCachedCards)
            {
                tailHost.Visibility = Visibility.Collapsed;
                return;
            }
            var c = ParkTheme.Current;
            var stack = new StackPanel
            {
                Spacing = 8,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center,
            };

            if (pending is not null)
            {
                stack.Children.Add(new ProgressRing { IsActive = true, Width = 24, Height = 24 });
            }
            else if (session.LastError is not null)
            {
                var verify = VerificationView.Action(session.LastError, RetryAsync);
                stack.Children.Add(new TextBlock
                {
                    Text = verify is null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成"),
                    FontSize = 11.5,
                    Foreground = c.OnSurfaceVariant,
                    TextWrapping = TextWrapping.Wrap,
                    TextAlignment = TextAlignment.Center,
                });
                stack.Children.Add(verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = RetryAsync(null)));
            }
            else if (session.HasNext)
            {
                stack.Children.Add(ParkKit.TonalButton(
                    L.Tr(session.AutoPaused ? "继续加载" : "加载更多"),
                    onClick: () =>
                    {
                        autoFillsSinceScroll = 0;
                        session.AutoPaused = false;
                        _ = LoadPageAsync(append: true, manual: true);
                    }));
            }
            else if (onEnterSite is not null)
            {
                stack.Children.Add(ParkKit.TonalButton(L.Tr("进入"), "\uE76C", onClick: onEnterSite));
            }

            tailHost.Children.Add(stack);
            tailHost.Visibility = stack.Children.Count > 0 ? Visibility.Visible : Visibility.Collapsed;
        }

        void RenderFromSession(bool resetRow = false)
        {
            if (resetRow)
            {
                cardRow.Children.Clear();
                renderedUids.Clear();
            }

            var block = AppHost.Instance.CurrentBlockEngine;
            var visibleItems = session.Items.Where(w => !block.IsBlocked(w)).ToList();

            hasCachedCards = false;
            if (visibleItems.Count == 0)
            {
                shelf.Children.Clear();
                if (!session.Initialized && session.LastError is null)
                {
                    var width = CurrentCardWidth();
                    shelf.MinHeight = CoverLayoutHelper.EstimatedShelfHeight(width, session.LockedAspect, isLive);
                    shelf.Children.Add(CoverLayoutHelper.BuildShelfSkeletonRow(shelf.ActualWidth, session.LockedAspect, isLive, width));
                }
                else if (session.LastError is not null)
                {
                    var verify = VerificationView.Action(session.LastError, RetryAsync);
                    var errRow = new FlowWrapPanel
                    {
                        VerticalSpacing = 8,
                        HorizontalSpacing = 12,
                        VerticalAlignment = VerticalAlignment.Center,
                        Margin = new Thickness(4, 12, 4, 12),
                    };
                    errRow.Children.Add(new TextBlock
                    {
                        Text = verify is null ? L.Tr("加载失败") : L.Tr("站点验证暂未完成"),
                        TextWrapping = TextWrapping.Wrap,
                        Foreground = ParkTheme.Current.OnSurfaceVariant,
                        VerticalAlignment = VerticalAlignment.Center,
                    });
                    errRow.Children.Add(verify ?? ParkKit.TonalButton(L.Tr("重试"), onClick: () => _ = RetryAsync(null)));
                    shelf.Children.Add(errRow);
                }
                else
                {
                    var emptyRow = new FlowWrapPanel
                    {
                        VerticalSpacing = 8,
                        HorizontalSpacing = 10,
                        VerticalAlignment = VerticalAlignment.Center,
                        Margin = new Thickness(4, 10, 4, 10),
                    };
                    emptyRow.Children.Add(new TextBlock
                    {
                        Text = L.Tr("没有结果"),
                        TextWrapping = TextWrapping.Wrap,
                        Foreground = ParkTheme.Current.OnSurfaceVariant,
                        VerticalAlignment = VerticalAlignment.Center,
                    });
                    if (session.HasNext)
                    {
                        emptyRow.Children.Add(ParkKit.TonalButton(L.Tr("继续加载"), onClick: () =>
                        {
                            session.AutoPaused = false;
                            _ = LoadPageAsync(append: true, manual: true);
                        }));
                    }
                    shelf.Children.Add(emptyRow);
                }
                return;
            }

            if (!shelf.Children.Contains(scroller))
            {
                shelf.Children.Clear();
                shelf.Children.Add(scroller);
            }

            if (cardRow.Children.Contains(tailHost))
                cardRow.Children.Remove(tailHost);

            var cw = CurrentCardWidth();
            // Build roughly two viewports, then append cached cards before requesting another page.
            var batch = Math.Max(8, (int)Math.Ceiling(2 * shelf.ActualWidth / (cw + cardRow.Spacing)));
            var limit = renderedUids.Count + batch;
            foreach (var work in visibleItems)
            {
                if (renderedUids.Count >= limit) { hasCachedCards = true; break; }
                if (!renderedUids.Add(work.Uid)) continue;
                var card = WorkCardBuilder.CreateCard(
                    work,
                    actions,
                    width: cw,
                    showSource: false,
                    bindTitle: titles.Bind,
                    aspectRatio: session.LockedAspect, horizontalShelf: true);
                cardRow.Children.Add(card);
            }

            ResizeCards();
            cardRow.Children.Add(tailHost);
            UpdateTail();
            scroller.ResetNearEndGuard();
        }

        // 前一页可能为空，或所有条目都被屏蔽。重试仍需沿用失败页的页码和游标。
        Task RetryAsync(SiteVerification? resume) =>
            LoadPageAsync(append: session.NextPage > 1, manual: true, resume: resume);

        async Task LoadPageAsync(bool append, bool manual = false, SiteVerification? resume = null)
        {
            if (!shelf.IsLoaded || AppSettings.Instance.DataSavingMode || !AppSettings.Instance.ShowsHomeWorks(source)) return;
            if (!manual && !visible) return;
            if (pending is not null) return;
            if (append && (!session.HasNext || (!manual && (session.AutoPaused || session.LastError is not null)))) return;

            using var request = new CancellationTokenSource();
            pending = request;
            session.LastError = null;

            if (!append)
            {
                if (manual || session.Initialized) session.Reset();
                RenderFromSession(resetRow: true);
            }
            else
            {
                UpdateTail();
            }

            var revision = session.Revision;
            var reqPage = append ? session.NextPage : 1;
            bool Superseded() => revision != session.Revision || session.NextPage != reqPage;
            try
            {
                if (!manual && !append)
                {
                    await Task.Delay(250, request.Token);
                    if (!visible || !shelf.IsLoaded) return;
                }
                await ShelfLoadGate.WaitAsync(request.Token);
                WorkPage page;
                try
                {
                    if (!manual && (!visible || !shelf.IsLoaded)) return;
                    if (Superseded()) { RenderFromSession(resetRow: !append); return; }
                    var reqCursor = append ? session.Cursor : null;
                    page = await AppHost.Instance.Sources.FetchFeedAsync(source, session.FeedKey, page: reqPage, cursor: reqCursor, ct: request.Token, resume: resume);
                }
                finally
                {
                    ShelfLoadGate.Release();
                }

                if (request.IsCancellationRequested || !shelf.IsLoaded) return;

                if (Superseded()) { RenderFromSession(resetRow: !append); return; }
                session.UpdatedAt = Environment.TickCount64;
                // Flatten BOTH page.Items and page.Sections, deduplicating by Uid (matching Android HomeFeed.kt)
                var incoming = new List<WorkItem>(page.Items.Count);
                foreach (var sec in page.Sections) incoming.AddRange(sec.Items);
                incoming.AddRange(page.Items);

                var fresh = new List<WorkItem>(incoming.Count);
                foreach (var w in incoming)
                {
                    if (!string.IsNullOrWhiteSpace(w.Id) && session.SeenUids.Add(w.Uid))
                        fresh.Add(w);
                }

                if (session.FirstBatchSize == 0 && fresh.Count > 0)
                {
                    session.FirstBatchSize = fresh.Count;
                    session.LockedAspect = CoverLayoutHelper.ComputeBatchAspect(fresh, manifest?.Type, manifest?.Category);
                }

                session.Items.AddRange(fresh);
                session.Initialized = true;
                session.NextPage = (append ? session.NextPage : 1) + 1;
                session.HasNext = page.HasNext;

                if (page.HasNext && !string.IsNullOrEmpty(page.Cursor))
                {
                    if (!session.SeenCursors.Add(page.Cursor))
                    {
                        session.HasNext = false;
                    }
                    else
                    {
                        session.Cursor = page.Cursor;
                    }
                }
                else
                {
                    session.Cursor = page.Cursor;
                }

                session.EmptyPages = fresh.Any(w => !AppHost.Instance.CurrentBlockEngine.IsBlocked(w)) ? 0 : session.EmptyPages + 1;
                session.AutoPaused = session.EmptyPages >= 3;
                if (session.EmptyPages > 0 && !session.AutoPaused && session.HasNext)
                {
                    var nextPage = session.NextPage;
                    shelf.DispatcherQueue.TryEnqueue(() =>
                    {
                        if (session.NextPage == nextPage) _ = LoadPageAsync(true);
                    });
                }

                RenderFromSession(resetRow: !append);
            }
            catch (Exception) when (request.IsCancellationRequested) { }
            catch (Exception error)
            {
                if (!request.IsCancellationRequested && !Superseded())
                {
                    session.UpdatedAt = Environment.TickCount64;
                    session.LastError = error;
                    session.Initialized = true;
                    RenderFromSession(resetRow: false);
                }
            }
            finally
            {
                if (ReferenceEquals(pending, request))
                {
                    pending = null;
                    if (shelf.IsLoaded) UpdateTail();
                }
            }
        }

        scroller.ScrollViewer.ViewChanged += (_, e) =>
        {
            if (Math.Abs(scroller.ScrollViewer.HorizontalOffset - lastUserOffset) > 40)
            {
                lastUserOffset = scroller.ScrollViewer.HorizontalOffset;
                autoFillsSinceScroll = 0;
            }
        };

        scroller.NearEndReached += () =>
        {
            if (!visible || pending is not null) return;
            if (hasCachedCards) { RenderFromSession(); return; }
            if (!session.HasNext || session.AutoPaused || session.LastError is not null) return;
            if (autoFillsSinceScroll >= 24) return;
            autoFillsSinceScroll++;
            _ = LoadPageAsync(append: true);
        };

        void CancelPending()
        {
            // 先解除占用，避免旧请求的 finally 清除新请求的加载状态。
            var previous = pending;
            pending = null;
            previous?.Cancel();
        }

        void Refresh()
        {
            CancelPending();
            session = GetOrCreateSession(source, defaultAspect);
            session.Reset();
            autoFillsSinceScroll = 0;
            if (visible) _ = LoadPageAsync(append: false, manual: true);
            else RenderFromSession(resetRow: true);
        }

        void UpdateLayout()
        {
            if (renderedUids.Count > 0)
            {
                ResizeCards();
                if (hasCachedCards) scroller.ResetNearEndGuard();
            }
            else if (!session.Initialized) RenderFromSession(resetRow: false);
        }
        void OnViewportChanged(object sender, SizeChangedEventArgs e) => UpdateLayout();
        shelf.SizeChanged += (_, e) =>
        {
            if (e.PreviousSize.Width != e.NewSize.Width) UpdateLayout();
        };

        // The initial viewport can arrive before Loaded. Restore a cached row only once,
        // and defer cards and image requests for offscreen shelves.
        bool restorePending = true;
        void ShowVisibleShelf()
        {
            if (!visible || !shelf.IsLoaded || pending is not null) return;
            if (restorePending)
            {
                restorePending = false;
                if (session.Initialized || session.LastError is not null)
                    RenderFromSession(resetRow: true);
            }
            if (!session.Initialized && session.LastError is null) _ = LoadPageAsync(append: false);
        }

        // Follow the latest-first switch. Rows whose site keeps the same feed stay as they are.
        void SyncFeed()
        {
            var current = GetOrCreateSession(source, defaultAspect);
            if (current.FeedKey == session.FeedKey) return;
            CancelPending();
            session = current;
            autoFillsSinceScroll = 0;
            restorePending = true;
            if (!session.Initialized) RenderFromSession(resetRow: true);
            ShowVisibleShelf();
        }

        void SettingChanged(SettingsDomain domain, string key)
        {
            if (key == "homePreferLatest")
                shelf.DispatcherQueue.TryEnqueue(() => { if (shelf.IsLoaded) SyncFeed(); });
        }

        shelf.EffectiveViewportChanged += (sender, e) =>
        {
            var rect = e.EffectiveViewport;
            visible = rect.Bottom > -160 && rect.Right > 0 && rect.Top < shelf.ActualHeight + 160 && rect.Left < shelf.ActualWidth;
            ShowVisibleShelf();
        };

        shelf.Loaded += (_, _) =>
        {
            for (var parent = VisualTreeHelper.GetParent(shelf); parent != null; parent = VisualTreeHelper.GetParent(parent))
            {
                if (parent is not ScrollViewer viewer) continue;
                pageScroll = viewer;
                viewer.SizeChanged += OnViewportChanged;
                break;
            }
            UpdateLayout();
            reload.Add(Refresh);
            AppSettings.Instance.Changed -= SettingChanged;
            AppSettings.Instance.Changed += SettingChanged;
            SyncFeed();
            ShowVisibleShelf();
        };

        shelf.Unloaded += (_, _) =>
        {
            if (pageScroll != null) pageScroll.SizeChanged -= OnViewportChanged;
            pageScroll = null;
            restorePending = true;
            reload.Remove(Refresh);
            AppSettings.Instance.Changed -= SettingChanged;
            CancelPending();
        };

        shelf.Children.Add(CoverLayoutHelper.BuildShelfSkeletonRow(0, session.LockedAspect, isLive));
        return shelf;
    }
}

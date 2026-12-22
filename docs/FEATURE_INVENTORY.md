# Android 功能入口索引

2026-12-22 · [回到第二轮报告](FEATURE_PARITY_R2.md)

扫描 Android 主应用 Kotlin 目录下的全部 134 个文件。控件列统计按钮、菜单、开关、弹窗、点击和长按等标识符出现次数，同一控件可能命中多次。键列统计文件内出现且能在[简体中文资源](../assets/i18n/zh-Hans.json)找到的中文字符串去重数。跨文件会重复。没有匹配的文件也保留，方便排查后台服务与动态入口。

示例列优先列出动作文案，每个文件最多四条。末列统计本文件中未在其他四端扫描目录发现同名键的数量。语言资源、共享代码、动态拼接或不同命名都会影响匹配，不能用它计算功能缺口。

| Android 文件 | 控件匹配 | 键 | 示例 | 仅此端同名 |
| --- | ---: | ---: | --- | ---: |
| [AccountPaste.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AccountPaste.kt) | 0 | 0 | — | 0 |
| [AggregateSearch.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AggregateSearch.kt) | 25 | 30 | 全部、取消、搜索、全部重试 | 6 |
| [AlbumPageData.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AlbumPageData.kt) | 0 | 0 | — | 0 |
| [AndroidSystemProxy.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AndroidSystemProxy.kt) | 0 | 0 | — | 0 |
| [AppInstaller.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AppInstaller.kt) | 0 | 0 | — | 0 |
| [AuthorPlaylistPages.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AuthorPlaylistPages.kt) | 16 | 15 | 取消、保存失败、播放全部、播放列表 | 2 |
| [AuthorPlaylists.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/AuthorPlaylists.kt) | 0 | 0 | — | 0 |
| [Backups.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Backups.kt) | 40 | 51 | 保存、删除、取消、复制 | 4 |
| [BatchSites.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BatchSites.kt) | 16 | 11 | 取消、启用、选择分类、已选择 {value0} 项 | 1 |
| [BlockSettings.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BlockSettings.kt) | 31 | 28 | 保存、取消、添加、取消屏蔽 | 5 |
| [BrowserChallengeInput.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BrowserChallengeInput.kt) | 0 | 0 | — | 0 |
| [BrowserConfirmation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BrowserConfirmation.kt) | 0 | 0 | — | 0 |
| [BundleReader.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/BundleReader.kt) | 14 | 8 | 导出、导出失败，请重试、分享、重试 | 0 |
| [CategoryManager.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CategoryManager.kt) | 31 | 18 | 删除、取消、设置分类、保存失败，请重试 | 0 |
| [ChapterReader.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterReader.kt) | 12 | 15 | 阅读设置、保存到相册、已保存到相册、保存失败，请重试 | 2 |
| [ChapterTranslation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ChapterTranslation.kt) | 0 | 3 | 随滚动翻译、全文翻译并保存、随滚动翻译并保存 | 1 |
| [ClientUpdates.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ClientUpdates.kt) | 28 | 35 | 取消、软件更新、下载并安装、检查软件更新 | 26 |
| [ComicExports.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicExports.kt) | 30 | 26 | 保存、删除、取消、导出 | 2 |
| [ComicImport.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicImport.kt) | 0 | 5 | 导入失败，请检查文件格式、已导入 {value0} 个文件、请选择 CBZ / ZIP 文件、全本 | 2 |
| [ComicLayouts.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicLayouts.kt) | 8 | 6 | 全部读完啦、重试、上一章、下一章 | 3 |
| [ComicOptions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicOptions.kt) | 12 | 50 | 重置滤镜、阅读设置、保存失败，请重试、灰 | 7 |
| [ComicPageActions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ComicPageActions.kt) | 0 | 0 | — | 0 |
| [CoverMotion.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CoverMotion.kt) | 0 | 0 | — | 0 |
| [CoverPicture.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/CoverPicture.kt) | 0 | 0 | — | 0 |
| [DecodedCovers.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DecodedCovers.kt) | 0 | 0 | — | 0 |
| [DetailComments.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailComments.kt) | 16 | 18 | 刷新、匿名、回复、收起 | 8 |
| [DetailMetadata.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailMetadata.kt) | 29 | 24 | 取消、复制、翻译、划词翻译 | 0 |
| [DetailMoreActions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailMoreActions.kt) | 6 | 11 | 已复制、复制标题、在浏览器中打开、在所有站点搜索标题 | 2 |
| [DetailOverview.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailOverview.kt) | 2 | 1 | {count} 页 | 0 |
| [DetailPreviews.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DetailPreviews.kt) | 5 | 5 | 自动、预览、加载更多预览、每行 {count} 个 | 2 |
| [DictionaryManager.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DictionaryManager.kt) | 21 | 27 | 取消、移除词库、立即下载、翻译包管理 | 0 |
| [Discovery.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Discovery.kt) | 50 | 88 | 全部、取消、搜索、跳转 | 11 |
| [DiscoveryFilters.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DiscoveryFilters.kt) | 21 | 24 | 取消、搜索、重置、收藏数 | 1 |
| [DomainNavigation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DomainNavigation.kt) | 51 | 27 | 全部、搜索、重置、全部内容 | 4 |
| [DownloadActions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadActions.kt) | 37 | 26 | 全部、删除、取消、播放 | 2 |
| [DownloadQueue.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadQueue.kt) | 0 | 3 | 下载、录制与翻译、无法启动后台下载，请返回应用后重试、任务进行中，切到后台后继续 | 3 |
| [DownloadTaskMenu.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/DownloadTaskMenu.kt) | 9 | 43 | 删除、已保存、已取消、下载失败 | 13 |
| [ExportFileProvider.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ExportFileProvider.kt) | 0 | 0 | — | 0 |
| [FavoriteMigration.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FavoriteMigration.kt) | 14 | 19 | 取消、复制、复制分类、搜索标题 | 4 |
| [FavoriteOptions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FavoriteOptions.kt) | 4 | 30 | 全部、已下载、最近添加、已下载徽标 | 10 |
| [FeedArticle.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FeedArticle.kt) | 11 | 6 | 下载、打开原站、播放视频、应用内收藏 | 0 |
| [FileExports.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FileExports.kt) | 0 | 0 | — | 0 |
| [FolderBooks.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FolderBooks.kt) | 0 | 0 | — | 0 |
| [FolderLibrary.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FolderLibrary.kt) | 23 | 15 | 取消、移除、在原站打开、添加文件夹 | 3 |
| [FoldViewport.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/FoldViewport.kt) | 0 | 0 | — | 0 |
| [GameDownloadEntry.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/GameDownloadEntry.kt) | 12 | 19 | 已保存、已取消、已复制、下载失败 | 2 |
| [GameResources.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/GameResources.kt) | 28 | 40 | 下载、取消、复制、已复制 | 8 |
| [GameSave.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/GameSave.kt) | 0 | 0 | — | 0 |
| [HistoryPage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HistoryPage.kt) | 32 | 25 | 取消、移除、全部域、全部站点 | 3 |
| [HomeFeed.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeFeed.kt) | 0 | 2 | 分页链接无效、需要确认访问 | 2 |
| [HomeFeedQueue.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeFeedQueue.kt) | 0 | 0 | — | 0 |
| [HomeSectionSelection.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeSectionSelection.kt) | 0 | 0 | — | 0 |
| [HomeShelves.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeShelves.kt) | 28 | 24 | 取消、查看全部、选择展示站点、保存失败，请重试 | 5 |
| [HomeSnapshots.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/HomeSnapshots.kt) | 0 | 0 | — | 0 |
| [KeywordPages.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/KeywordPages.kt) | 0 | 0 | — | 0 |
| [LibraryCover.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryCover.kt) | 3 | 2 | 本地、重试 | 1 |
| [LibraryFilters.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryFilters.kt) | 25 | 33 | 保存、取消、收藏、更新 | 4 |
| [LibraryUpdates.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LibraryUpdates.kt) | 26 | 29 | 下载、全部、取消、书库更新 | 5 |
| [LiveCaptureService.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LiveCaptureService.kt) | 0 | 0 | — | 0 |
| [LiveChat.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LiveChat.kt) | 6 | 6 | 全屏、上半屏、下半屏、重试弹幕 | 0 |
| [LivePlayer.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/LivePlayer.kt) | 27 | 19 | 删除、取消、播放、删除录制 | 1 |
| [MainActivity.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MainActivity.kt) | 6 | 21 | 已复制、复制诊断信息、保存失败，请重试、复制失败，请重试 | 7 |
| [ManualSiteReader.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ManualSiteReader.kt) | 13 | 9 | 取消、打开原站、完成、重试 | 1 |
| [MediaAlbum.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MediaAlbum.kt) | 22 | 22 | 全部、取消、保存失败，请重试、刷新 | 5 |
| [MetadataResources.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/MetadataResources.kt) | 15 | 15 | 搜索、已复制、复制番号、复制磁链 | 2 |
| [NativeCrashLog.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NativeCrashLog.kt) | 0 | 0 | — | 0 |
| [NovelReader.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelReader.kt) | 89 | 77 | 保存、删除、取消、跳转 | 6 |
| [NovelScrollContent.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelScrollContent.kt) | 0 | 0 | — | 0 |
| [NovelSpeech.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/NovelSpeech.kt) | 0 | 0 | — | 0 |
| [OfflineLibrary.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OfflineLibrary.kt) | 48 | 58 | 全部、删除、取消、下载完成 | 6 |
| [OnboardingSetup.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnboardingSetup.kt) | 10 | 20 | 取消全选、保存失败，请重试、设备没有设置锁屏或生物识别，无法开启、全选 | 4 |
| [OnlineDetail.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineDetail.kt) | 52 | 52 | 播放、取消选择、打开目录、立即播放 | 12 |
| [OnlineGame.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/OnlineGame.kt) | 16 | 18 | 取消、导入、导入游戏存档、已导入游戏存档 | 1 |
| [ParkApplication.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ParkApplication.kt) | 0 | 0 | — | 0 |
| [ParkColors.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ParkColors.kt) | 0 | 0 | — | 0 |
| [ParkControls.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ParkControls.kt) | 21 | 3 | 搜索、清空、返回 | 0 |
| [ParkKit.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ParkKit.kt) | 10 | 1 | 已收藏 | 0 |
| [ParkPlayer.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ParkPlayer.kt) | 0 | 0 | — | 0 |
| [PlayerFeedback.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/PlayerFeedback.kt) | 0 | 3 | {speed} 倍速播放中、快进 {seconds} 秒、快退 {seconds} 秒 | 3 |
| [PluginManager.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/PluginManager.kt) | 36 | 32 | 取消、移除、取消全选、取消选择 | 3 |
| [Rankings.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Rankings.kt) | 15 | 23 | 搜索、打开原站、搜索站点、无法打开原站 | 2 |
| [RankingWorkInfo.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RankingWorkInfo.kt) | 4 | 2 | 选择作品、未找到作品资料 | 0 |
| [ReaderBackPreview.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReaderBackPreview.kt) | 0 | 0 | — | 0 |
| [RecentHistoryCards.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RecentHistoryCards.kt) | 4 | 8 | 本地导入、继续播放、播放进度 {seconds} 秒、更多 | 3 |
| [RecentWorkActions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RecentWorkActions.kt) | 3 | 12 | 打开详情、设置分类、应用内收藏、删除阅读记录 | 2 |
| [ReverseImage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseImage.kt) | 5 | 5 | 取消、在图片上拖动选择区域；保留需要识别的画面、应用裁剪、裁剪图片 | 0 |
| [ReverseSearch.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/ReverseSearch.kt) | 55 | 44 | 删除、取消、已取消、取消全选 | 2 |
| [RootNavigation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RootNavigation.kt) | 1 | 4 | 下载、收藏、发现、我的 | 0 |
| [RuntimeJournal.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RuntimeJournal.kt) | 0 | 0 | — | 0 |
| [RuntimeLogPage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/RuntimeLogPage.kt) | 4 | 15 | 导出诊断日志、刷新、脱敏模式、运行日志 | 3 |
| [SearchField.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SearchField.kt) | 8 | 5 | 搜索、清空、粘贴、剪贴板没有可粘贴的文字 | 3 |
| [SearchVisibility.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SearchVisibility.kt) | 8 | 16 | 全部、其他、图片、小说 | 0 |
| [SelectableArticleText.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SelectableArticleText.kt) | 5 | 4 | 翻译、复制译文、翻译失败，请重试、关闭 | 0 |
| [SettingsGroup.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsGroup.kt) | 6 | 0 | — | 0 |
| [SettingsPage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SettingsPage.kt) | 6 | 142 | 保存、更新、已保存、已启用 | 45 |
| [SiteBrowserHeader.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteBrowserHeader.kt) | 18 | 12 | 内容翻译、站点设置、切换为卡片、跳转指定页 | 4 |
| [SiteBrowseState.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteBrowseState.kt) | 2 | 3 | 加载中…、加载更多、继续加载 | 0 |
| [SiteDisplayOrder.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteDisplayOrder.kt) | 0 | 0 | — | 0 |
| [SiteDocumentPage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteDocumentPage.kt) | 11 | 9 | 取消、打开、无法打开链接、在浏览器中打开 | 2 |
| [SiteInstallDialogs.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInstallDialogs.kt) | 18 | 25 | 取消、取消全选、添加站点、部分站点更新失败 | 5 |
| [SiteInteractions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteInteractions.kt) | 14 | 14 | 取消、原站收藏、取消原站喜好、已保存到原站 | 3 |
| [SiteOrderPage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SiteOrderPage.kt) | 34 | 39 | 全部、取消、取消全选、取消探测 | 10 |
| [SourceOptions.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SourceOptions.kt) | 36 | 31 | 保存、取消、未设置、打开原站 | 9 |
| [Storage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Storage.kt) | 0 | 0 | — | 0 |
| [StoragePage.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/StoragePage.kt) | 17 | 22 | 删除、取消、下载位置、全部下载 | 3 |
| [SubscriptionEditor.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionEditor.kt) | 11 | 13 | 保存、取消、添加订阅、编辑订阅 | 0 |
| [SubscriptionEvents.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionEvents.kt) | 20 | 14 | 删除、取消、管理、全部标为已读 | 0 |
| [SubscriptionSource.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionSource.kt) | 16 | 14 | 取消、打开、搜索、账号与站点设置 | 2 |
| [SubscriptionUpdates.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/SubscriptionUpdates.kt) | 42 | 31 | 取消、移除、管理、添加订阅 | 3 |
| [TavernBooks.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernBooks.kt) | 9 | 11 | 保存、导入、保存失败，请重试、导入失败，请检查文件格式 | 2 |
| [TavernConversation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernConversation.kt) | 55 | 49 | 保存、删除、取消、已导出 | 1 |
| [TavernCreation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernCreation.kt) | 27 | 47 | 保存、取消、选择模型、AI 服务设置 | 1 |
| [TavernLibrary.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernLibrary.kt) | 80 | 68 | 保存、删除、取消、启用 | 7 |
| [TavernService.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernService.kt) | 0 | 0 | — | 0 |
| [TavernSourceDetail.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TavernSourceDetail.kt) | 29 | 34 | 取消、编辑、已保存、已导出 | 9 |
| [Translation.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/Translation.kt) | 19 | 14 | 取消、内容翻译、多语言搜索、翻译并搜索 | 2 |
| [TranslationService.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/TranslationService.kt) | 0 | 0 | — | 0 |
| [UpdateWork.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/UpdateWork.kt) | 0 | 5 | 书库更新、订阅更新、订阅内容有更新、打开应用查看更新 | 0 |
| [UpgradeRecovery.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/UpgradeRecovery.kt) | 0 | 0 | — | 0 |
| [VerticalMovies.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VerticalMovies.kt) | 32 | 22 | 取消、播放、应用内收藏、媒体播放失败 | 2 |
| [VideoControls.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoControls.kt) | 0 | 23 | 播放、切换横竖屏、丢帧、倍速 | 12 |
| [VideoGestures.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoGestures.kt) | 0 | 5 | {speed} 倍速播放中、还原、还原画面缩放与旋转、快进 {seconds} 秒 | 5 |
| [VideoMenu.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoMenu.kt) | 4 | 7 | 播放就绪后可见详细信息、倍速、字幕、选集 | 3 |
| [VideoMotion.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoMotion.kt) | 0 | 0 | — | 0 |
| [VideoReader.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VideoReader.kt) | 26 | 11 | 保存失败、媒体播放失败、保存失败，请重试、刷新 | 1 |
| [VoiceDirectory.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoiceDirectory.kt) | 8 | 12 | 全部、类型、视频、语言 | 1 |
| [VoicePlaybackService.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlaybackService.kt) | 0 | 0 | — | 0 |
| [VoicePlayer.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/VoicePlayer.kt) | 24 | 14 | 播放、后台播放、播放设置、离线播放 | 0 |
| [WebVideo.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WebVideo.kt) | 0 | 3 | 媒体播放失败、播放器跳转地址未获授权 | 2 |
| [WorkCardInfo.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkCardInfo.kt) | 0 | 11 | 带视频、点赞数、纯音频、中文字幕 | 2 |
| [WorkDownload.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkDownload.kt) | 27 | 17 | 下载、删除、取消、下载失败 | 1 |
| [WorkFavoriteAction.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkFavoriteAction.kt) | 7 | 6 | 取消、收藏到、仍然收藏、打开已有 | 0 |
| [WorkListPosition.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkListPosition.kt) | 1 | 1 | 回到顶部 | 0 |
| [WorkUndo.kt](../clients/android/app/src/main/kotlin/com/hentaipark/hentai_park/WorkUndo.kt) | 0 | 6 | 已收藏、已取消收藏、保存失败，请重试、撤销 | 0 |

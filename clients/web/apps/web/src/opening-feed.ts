export function openingFeed(manifest: Record<string, unknown>, preferLatest: unknown): string {
  const feeds = Array.isArray(manifest.feeds) ? manifest.feeds : [];
  if (preferLatest === true) {
    const key = ['latest', 'recent', 'new'].find(key => feeds.some(feed => feed.key === key));
    if (key) return key;
  }
  return String(manifest.defaultFeed ?? feeds[0]?.key ?? '');
}

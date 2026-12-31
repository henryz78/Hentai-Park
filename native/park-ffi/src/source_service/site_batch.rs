use super::*;
use std::sync::atomic::{AtomicUsize, Ordering};

// 只有只读预览和检测可以并发执行。插件安装仍按用户审阅的顺序逐项提交。
pub(super) fn run<T: Send>(
    request: &Request,
    count: usize,
    limit: usize,
    task: impl Fn(usize) -> Result<T> + Sync,
) -> Result<Vec<T>> {
    request.begin_site_batch(count);
    let next = AtomicUsize::new(0);
    let worker = || -> Result<Vec<_>> {
        let mut items = Vec::new();
        while !request.cancelled.is_cancelled() {
            let index = next.fetch_add(1, Ordering::Relaxed);
            if index >= count {
                break;
            }
            items.push(task(index)?);
            request.finish_site_item();
        }
        Ok(items)
    };
    let results = std::thread::scope(|scope| -> Result<Vec<_>> {
        let mut workers = Vec::new();
        for _ in 0..count.min(limit) {
            // QuickJS 本身允许 2 MiB 栈空间，额外留出宿主调用空间。
            let Ok(handle) = std::thread::Builder::new()
                .stack_size(4 * 1024 * 1024)
                .spawn_scoped(scope, worker)
            else {
                break;
            };
            workers.push(handle);
        }
        if count != 0 && workers.is_empty() {
            return Err(SourceFailure::Storage);
        }
        let mut all = Vec::with_capacity(count);
        for handle in workers {
            all.extend(handle.join().map_err(|_| SourceFailure::Storage)??);
        }
        Ok(all)
    })?;
    if request.cancelled.is_cancelled() {
        return Err(SourceFailure::Cancelled);
    }
    Ok(results)
}

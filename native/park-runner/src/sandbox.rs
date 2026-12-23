//! 执行任何脚本之前收紧进程权限，等价于 Node 运行器的 `--permission`：插件只通过标准输入输出与主服务交互，
//! 不需要再读写文件、联网或启动其他程序。只在 Linux 上生效，其他系统保持原样。
//! `enter` 返回没能启用的层，由主服务记录；具体原因写到标准错误，手动运行时可见。

#[cfg(target_os = "linux")]
extern "C" {
    fn tzset();
}

#[cfg(target_os = "linux")]
pub fn enter() -> Vec<&'static str> {
    use landlock::{Access, AccessFs, AccessNet, Ruleset, RulesetAttr, RulesetStatus, ABI};
    let mut unavailable = Vec::new();
    // 收紧后读不到时区文件：先让 libc 加载并缓存一次本地时区，插件里的日期计算才与 Node 运行器一致。
    unsafe {
        tzset();
        let now = libc::time(std::ptr::null_mut());
        let mut tm: libc::tm = std::mem::zeroed();
        libc::localtime_r(&now, &mut tm);
    }
    unsafe {
        if libc::prctl(libc::PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0 {
            unavailable.push("no_new_privs");
        }
    }
    // 文件系统与 TCP：声明全部权限但不放行任何路径，之后新的打开、连接都会被拒绝；已打开的标准输入输出不受影响。
    let abi = ABI::V4;
    let landlock = Ruleset::default()
        .handle_access(AccessFs::from_all(abi))
        .and_then(|r| r.handle_access(AccessNet::from_all(abi)))
        .and_then(|r| r.create())
        .and_then(|r| r.restrict_self());
    match landlock {
        Ok(status) if status.ruleset != RulesetStatus::NotEnforced => {}
        Ok(_) => unavailable.push("landlock"),
        Err(error) => {
            eprintln!("[sandbox] landlock: {error}");
            unavailable.push("landlock");
        }
    }
    // 系统调用黑名单：网络、启动程序、调试、挂载、io_uring、bpf 等一律返回 EPERM。
    use seccompiler::{apply_filter, BpfProgram, SeccompAction, SeccompFilter, SeccompRule, TargetArch};
    use std::collections::BTreeMap;
    let arch = match std::env::consts::ARCH {
        "x86_64" => Some(TargetArch::x86_64),
        "aarch64" => Some(TargetArch::aarch64),
        _ => None,
    };
    if let Some(arch) = arch {
        let denied: Vec<i64> = vec![
            libc::SYS_socket, libc::SYS_connect, libc::SYS_bind, libc::SYS_listen, libc::SYS_accept, libc::SYS_accept4,
            libc::SYS_sendto, libc::SYS_recvfrom, libc::SYS_sendmsg, libc::SYS_recvmsg,
            libc::SYS_execve, libc::SYS_execveat, libc::SYS_ptrace, libc::SYS_process_vm_readv, libc::SYS_process_vm_writev,
            libc::SYS_mount, libc::SYS_umount2, libc::SYS_pivot_root, libc::SYS_chroot, libc::SYS_setns, libc::SYS_unshare,
            libc::SYS_io_uring_setup, libc::SYS_bpf, libc::SYS_userfaultfd, libc::SYS_perf_event_open, libc::SYS_kexec_load,
            libc::SYS_open_by_handle_at, libc::SYS_init_module, libc::SYS_finit_module, libc::SYS_delete_module,
        ];
        let rules: BTreeMap<i64, Vec<SeccompRule>> = denied.into_iter().map(|n| (n, Vec::new())).collect();
        match SeccompFilter::new(rules, SeccompAction::Allow, SeccompAction::Errno(libc::EPERM as u32), arch)
            .and_then(|f| BpfProgram::try_from(f))
            .map_err(|e| e.to_string())
            .and_then(|p| apply_filter(&p).map_err(|e| e.to_string()))
        {
            Ok(()) => {}
            Err(error) => {
                eprintln!("[sandbox] seccomp: {error}");
                unavailable.push("seccomp");
            }
        }
    } else {
        unavailable.push("seccomp");
    }
    unavailable
}

#[cfg(not(target_os = "linux"))]
pub fn enter() -> Vec<&'static str> {
    vec!["landlock", "seccomp"]
}

/// 排查用，只在手动运行时有效（主服务启动运行器时不传环境变量）：PARK_RUNNER_SELFTEST=1 时在收紧后尝试被禁止的操作并把结果写到标准错误。
pub fn selftest() {
    let open = std::fs::read_to_string("/etc/passwd").map(|_| "允许").unwrap_or("拒绝");
    let write = std::fs::write("/tmp/park-runner-selftest", b"x").map(|_| "允许").unwrap_or("拒绝");
    let net = std::net::TcpStream::connect_timeout(&"1.1.1.1:80".parse().unwrap(), std::time::Duration::from_millis(500))
        .map(|_| "允许")
        .unwrap_or("拒绝");
    let exec = std::process::Command::new("/bin/true").status().map(|_| "允许").unwrap_or("拒绝");
    eprintln!("selftest 读文件:{open} 写文件:{write} 联网:{net} 启动程序:{exec}");
}

using System.Diagnostics;
using System.IO.Compression;
using Park.App.Interop;
using Park.Core.Configuration;
using Park.Core.Localization;

namespace Park.App.Services;

internal static class PackageInstaller
{
    private const string Command = "--finish-portable-update";
    private const string Prefix = ".hp-update-";
    private const string Exe = "HentaiPark.exe";

    private static bool SafeEntry(ZipArchiveEntry entry)
    {
        var name = entry.FullName.TrimEnd('/', '\\');
        var parts = name.Split('/', '\\');
        return !name.Contains(':') && !parts[0].Equals("data", StringComparison.OrdinalIgnoreCase) &&
            !parts[0].StartsWith(Prefix, StringComparison.OrdinalIgnoreCase) &&
            !parts[0].Equals(".previous", StringComparison.OrdinalIgnoreCase) &&
            parts.All(p => p.Length > 0 && !p.EndsWith('.') && !p.EndsWith(' '));
    }

    public static Action Prepare(string file)
    {
        var start = new ProcessStartInfo { UseShellExecute = true };
        if (!AppPaths.IsPortable)
        {
            start.FileName = file;
            start.ArgumentList.Add("/DIR=" + Path.TrimEndingDirectorySeparator(AppContext.BaseDirectory));
        }
        else
        {
            using var zip = ZipFile.OpenRead(file);
            if (zip.GetEntry(Exe) == null || zip.GetEntry("portable.flag") == null ||
                zip.Entries.Sum(e => e.Length) > 4L * 1024 * 1024 * 1024 ||
                zip.Entries.Any(entry => !SafeEntry(entry)))
                throw new InvalidDataException();
            var stage = Directory.CreateDirectory(Path.Combine(AppContext.BaseDirectory, Prefix + Guid.NewGuid().ToString("N")));
            zip.ExtractToDirectory(stage.FullName);
            start.FileName = Path.Combine(stage.FullName, Exe);
            start.WorkingDirectory = stage.FullName;
            start.ArgumentList.Add(Command);
            start.ArgumentList.Add(Environment.ProcessId.ToString());
        }
        // Preserve the Windows reputation / publisher checks even for a locally cached package.
        File.WriteAllText(start.FileName + ":Zone.Identifier", "[ZoneTransfer]\r\nZoneId=3\r\n");
        return () => Process.Start(start)?.Dispose();
    }

    // A verified new copy runs outside the locked files. No target paths are taken from arguments.
    public static bool FinishPortableUpdate()
    {
        var args = Environment.GetCommandLineArgs();
        if (args.Length != 3 || args[1] != Command) return false;
        try
        {
            var stage = new DirectoryInfo(AppContext.BaseDirectory);
            var root = stage.Parent ?? throw new InvalidDataException();
            if (!stage.Name.StartsWith(Prefix, StringComparison.Ordinal) ||
                !Guid.TryParseExact(stage.Name[Prefix.Length..], "N", out _) || !AppPaths.IsPortable ||
                !File.Exists(Path.Combine(root.FullName, "portable.flag")) ||
                !int.TryParse(args[2], out var pid)) throw new InvalidDataException();
            try
            {
                using var process = Process.GetProcessById(pid);
                if (!process.WaitForExit(60000)) throw new IOException();
            }
            catch (ArgumentException) { /* Previous instance already exited. */ }
            var previous = Path.Combine(stage.FullName, ".previous");
            var files = stage.GetFiles("*", SearchOption.AllDirectories);
            var moved = new Stack<(string Destination, string? Backup)>();
            try
            {
                foreach (var source in files)
                {
                    var relative = Path.GetRelativePath(stage.FullName, source.FullName);
                    var parts = relative.Split(Path.DirectorySeparatorChar);
                    if (parts[0].Equals("data", StringComparison.OrdinalIgnoreCase) ||
                        parts[0].StartsWith(Prefix, StringComparison.OrdinalIgnoreCase) ||
                        parts[0] == ".previous") throw new InvalidDataException();
                    var parent = root;
                    foreach (var name in parts.SkipLast(1))
                    {
                        parent = parent.CreateSubdirectory(name);
                        if (parent.Attributes.HasFlag(FileAttributes.ReparsePoint)) throw new IOException();
                    }
                    var destination = Path.Combine(parent.FullName, source.Name);
                    if (Directory.Exists(destination)) throw new IOException();
                    if (File.Exists(destination))
                    {
                        var backup = Path.Combine(previous, relative);
                        Directory.CreateDirectory(Path.GetDirectoryName(backup)!);
                        File.Move(destination, backup);
                        moved.Push((destination, backup));
                        source.CopyTo(destination);
                    }
                    else
                    {
                        source.CopyTo(destination);
                        moved.Push((destination, null));
                    }
                }
                Process.Start(new ProcessStartInfo(Path.Combine(root.FullName, Exe)) { WorkingDirectory = root.FullName })?.Dispose();
            }
            catch
            {
                foreach (var (path, backup) in moved)
                {
                    // A locked destination must not prevent restoration of unrelated files.
                    try
                    {
                        if (backup != null) File.Move(backup, path, true);
                        else File.Delete(path);
                    }
                    catch (IOException) { /* Keep the backup for manual recovery. */ }
                    catch (UnauthorizedAccessException) { }
                }
                throw;
            }
        }
        catch { NativeWindowHelper.ShowStartupError(L.Tr("无法下载或安装更新，请重试或前往官方发布页"), L.IsRtl); }
        return true;
    }
}

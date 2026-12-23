using System.Text.Json;
using System.Text.RegularExpressions;
using YsFourcut.Host.Jobs;

namespace YsFourcut.Host.Ops;

public sealed record ArchiveFile(string Name, long Bytes, DateTimeOffset At);

public sealed record ArchiveDay(string Day, int Files, long Bytes);

/// <summary>
/// 95번(운영자 요청): 서버에 온 이미지를 모두 날짜별 폴더에 남긴다.
/// 원본 컷·AI 입력/결과·출력 PNG 3종·최종 비트맵. 운영자가 관리자 보관함에서 확인 후 지운다.
/// 파일 이름: HHmmss-fff_세션8_작업8_이름.확장자 (작업 없으면 '-').
/// </summary>
public sealed partial class ImageArchive(string? stateDirectory, TimeProvider clock, OpsLog ops)
{
    private const long MinFreeBytes = 500L * 1024 * 1024;

    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    public string? Root { get; } = stateDirectory is null ? null : Path.Combine(stateDirectory, "archive");

    [GeneratedRegex(@"^\d{4}-\d{2}-\d{2}$")]
    private static partial Regex DayPattern();

    [GeneratedRegex(@"^[A-Za-z0-9._\-]{1,160}$")]
    private static partial Regex NamePattern();

    /// <summary>저장한 (날짜, 파일 이름). 저장하지 못했으면 null.</summary>
    public (string Day, string Name)? Save(string? session, string? job, string name, byte[] bytes)
    {
        if (Root is null) return null;
        try
        {
            var now = clock.GetUtcNow().ToLocalTime();
            var dir = Path.Combine(Root, now.ToString("yyyy-MM-dd"));
            Directory.CreateDirectory(dir);
            if (new DriveInfo(Path.GetPathRoot(Path.GetFullPath(dir))!).AvailableFreeSpace < MinFreeBytes)
            {
                ops.Error("archive", "디스크 여유 공간이 500MB보다 적어 이미지를 저장하지 않았어요. 보관함을 비워 주세요.", session, job, name);
                return null;
            }

            var file = $"{now:HHmmss-fff}_{Part(OpsLog.Short(session))}_{Part(job?[..Math.Min(8, job.Length)])}_{Clean(name)}";
            File.WriteAllBytes(Path.Combine(dir, file), bytes);
            return (now.ToString("yyyy-MM-dd"), file);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            ops.Error("archive", "이미지를 보관함에 저장하지 못했어요.", session, job, $"{name}: {ex.Message}");
            return null;
        }
    }

    /// <summary>회차 기록처럼 이름이 고정된 파일을 덮어쓴다.</summary>
    public void WriteFixed(string day, string name, byte[] bytes)
    {
        if (Root is null || !DayPattern().IsMatch(day) || !NamePattern().IsMatch(name)) return;
        try
        {
            var dir = Path.Combine(Root, day);
            Directory.CreateDirectory(dir);
            // 쓰다 꺼져도 앞 내용이 반쪽으로 남지 않게 임시 파일에 쓴 뒤 바꿔 끼운다.
            var target = Path.Combine(dir, name);
            var temp = target + ".tmp";
            File.WriteAllBytes(temp, bytes);
            File.Move(temp, target, overwrite: true);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            ops.Error("archive", "회차 기록을 저장하지 못했어요.", null, null, $"{name}: {ex.Message}");
        }
    }

    /// <summary>모든 날짜의 name 패턴 파일(최근 것부터).</summary>
    public IEnumerable<(string Day, string Path)> FindAll(string pattern)
    {
        if (Root is null || !Directory.Exists(Root)) yield break;
        foreach (var d in Days())
        {
            string[] files;
            try
            {
                files = Directory.GetFiles(Path.Combine(Root, d.Day), pattern);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                continue; // 못 읽는 날짜 폴더 하나 때문에 전체를 멈추지 않는다.
            }

            foreach (var f in files.OrderByDescending(f => f))
            {
                yield return (d.Day, f);
            }
        }
    }

    /// <summary>파일 내용. 없거나(방금 지움) 못 읽으면 null.</summary>
    public byte[]? Read(string day, string name)
    {
        if (FilePath(day, name) is not { } path) return null;
        try
        {
            return File.ReadAllBytes(path);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }

    /// <summary>다시 출력용 최종 1비트 비트맵. 재시작 뒤에도 보관함에서 다시 출력할 수 있다.</summary>
    public void SaveBitmap(string session, string job, DecodedBitmap bitmap)
        => Save(session, job, $"bitmap-{job}.json", JsonSerializer.SerializeToUtf8Bytes(bitmap, Json));

    public static DecodedBitmap? ReadBitmap(byte[] bytes)
    {
        try
        {
            // 파일이 잘렸거나 손으로 고쳐졌으면 다시 출력하지 않는다(실물 모드에서 '결과 불명'이 되지 않게).
            return JsonSerializer.Deserialize<DecodedBitmap>(bytes, Json) is { } b
                && b.Data is not null && b.SourceDigest is not null
                && b.WidthDots > 0 && b.HeightDots > 0
                && b.StrideBytes == (b.WidthDots + 7) / 8
                && b.Data.Length == b.StrideBytes * b.HeightDots
                ? b
                : null;
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public IReadOnlyList<ArchiveDay> Days()
    {
        if (Root is null || !Directory.Exists(Root)) return [];
        return [.. new DirectoryInfo(Root).GetDirectories()
            .Where(d => DayPattern().IsMatch(d.Name))
            .OrderByDescending(d => d.Name)
            .Select(d =>
            {
                try
                {
                    var files = d.GetFiles();
                    return new ArchiveDay(d.Name, files.Length, files.Sum(f => f.Length));
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    return new ArchiveDay(d.Name, 0, 0); // 못 읽는 폴더(권한·방금 지움)
                }
            })];
    }

    public IReadOnlyList<ArchiveFile>? Files(string day)
    {
        var dir = DayDir(day);
        return dir is null ? null : [.. new DirectoryInfo(dir).GetFiles()
            .OrderByDescending(f => f.Name)
            .Select(f => new ArchiveFile(f.Name, f.Length, f.LastWriteTimeUtc))];
    }

    /// <summary>경로 조작을 막고 실제 있는 파일만 돌려준다.</summary>
    public string? FilePath(string day, string name)
    {
        var dir = DayDir(day);
        if (dir is null || !NamePattern().IsMatch(name)) return null;
        var path = Path.Combine(dir, name);
        return File.Exists(path) ? path : null;
    }

    /// <summary>지운 파일 수와 못 지운 날짜·파일. 하나가 실패해도 나머지는 지운다.</summary>
    public (int Deleted, IReadOnlyList<string> Failed) Delete(string? day, string? name)
    {
        if (Root is null || !Directory.Exists(Root)) return (0, []);
        var failed = new List<string>();
        var deleted = 0;

        if (name is null)
        {
            var days = day is null ? Days().Select(d => d.Day) : DayDir(day) is null ? [] : [day];
            foreach (var d in days)
            {
                var dir = Path.Combine(Root, d);
                var before = SafeFiles(dir).Length;
                try
                {
                    Directory.Delete(dir, true);
                    deleted += before;
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
                {
                    // 부스가 마침 오늘 폴더에 쓰는 중이거나 못 지우는 하위 폴더가 있으면 폴더째 못 지운다.
                    // 남은 파일을 하나씩 지우고, 실제로 사라진 만큼만 센다.
                    foreach (var f in SafeFiles(dir))
                    {
                        try
                        {
                            File.Delete(f);
                        }
                        catch (Exception fx) when (fx is IOException or UnauthorizedAccessException)
                        {
                            failed.Add($"{d}/{Path.GetFileName(f)}");
                        }
                    }

                    deleted += before - SafeFiles(dir).Length;
                    if (failed.Count == 0 || !failed[^1].StartsWith(d, StringComparison.Ordinal)) failed.Add(d);
                }
            }

            return (deleted, failed);
        }

        var path = day is null ? null : FilePath(day, name);
        if (path is null) return (0, []);
        try
        {
            File.Delete(path);
            return (1, []);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return (0, [$"{day}/{name}"]);
        }
    }

    private static string[] SafeFiles(string dir)
    {
        try
        {
            return Directory.Exists(dir) ? Directory.GetFiles(dir) : [];
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return [];
        }
    }

    private string? DayDir(string day)
    {
        if (Root is null || !DayPattern().IsMatch(day)) return null;
        var dir = Path.Combine(Root, day);
        return Directory.Exists(dir) ? dir : null;
    }

    private static string Part(string? value) => string.IsNullOrEmpty(value) ? "-" : Clean(value);

    private static string Clean(string value)
    {
        var cleaned = new string([.. value.Select(c => char.IsAsciiLetterOrDigit(c) || c is '.' or '-' ? c : '-')]);
        return cleaned.Length > 100 ? cleaned[..100] : cleaned;
    }
}

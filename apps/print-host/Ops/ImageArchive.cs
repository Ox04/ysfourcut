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
            File.WriteAllBytes(Path.Combine(dir, name), bytes);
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
            foreach (var f in Directory.GetFiles(Path.Combine(Root, d.Day), pattern).OrderByDescending(f => f))
            {
                yield return (d.Day, f);
            }
        }
    }

    public byte[]? Read(string day, string name) => FilePath(day, name) is { } path ? File.ReadAllBytes(path) : null;

    /// <summary>다시 출력용 최종 1비트 비트맵. 재시작 뒤에도 보관함에서 다시 출력할 수 있다.</summary>
    public void SaveBitmap(string session, string job, DecodedBitmap bitmap)
        => Save(session, job, $"bitmap-{job}.json", JsonSerializer.SerializeToUtf8Bytes(bitmap, Json));

    public static DecodedBitmap? ReadBitmap(byte[] bytes)
    {
        try
        {
            return JsonSerializer.Deserialize<DecodedBitmap>(bytes, Json);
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
                var files = d.GetFiles();
                return new ArchiveDay(d.Name, files.Length, files.Sum(f => f.Length));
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

    public int Delete(string? day, string? name)
    {
        if (Root is null || !Directory.Exists(Root)) return 0;
        if (day is null)
        {
            var count = Days().Sum(d => d.Files);
            foreach (var d in Days()) Directory.Delete(Path.Combine(Root, d.Day), true);
            return count;
        }

        if (name is null)
        {
            var dir = DayDir(day);
            if (dir is null) return 0;
            var count = Directory.GetFiles(dir).Length;
            Directory.Delete(dir, true);
            return count;
        }

        var path = FilePath(day, name);
        if (path is null) return 0;
        File.Delete(path);
        return 1;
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

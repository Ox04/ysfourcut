using System.Text.Json;

namespace YsFourcut.Host.Ops;

/// <summary>
/// 95번: 관리자 화면용 운영 로그. 출력·AI 변환·리모컨·세션·API 오류·화면 오류를 한 줄씩 남긴다.
/// 메모리에 최근 1000건, 파일(state/ops-log.jsonl, 2MB 넘으면 .1로 한 번 돌림)에 텍스트만 쓴다.
/// 사진·비트맵·base64·키는 넣지 않는다(호출하는 쪽에서 문자열만 넘긴다, 길이도 자른다).
/// </summary>
public sealed record OpsEntry(
    long Seq,
    DateTimeOffset At,
    string Level,
    string Area,
    string Message,
    string? Session,
    string? Job,
    string? Detail);

public static class OpsLevels
{
    public const string Info = "info";
    public const string Warn = "warn";
    public const string Error = "error";

    public static bool IsValid(string? level) => level is Info or Warn or Error;
}

public sealed class OpsLog
{
    private const int MaxEntries = 1000;
    private const int MaxText = 600;
    private const long MaxFileBytes = 2 * 1024 * 1024;
    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    private readonly object _gate = new();
    private readonly LinkedList<OpsEntry> _entries = new();
    private readonly string? _path;
    private readonly TimeProvider _clock;
    private long _seq;

    public OpsLog(string? stateDirectory, TimeProvider clock)
    {
        _clock = clock;
        _path = stateDirectory is null ? null : Path.Combine(stateDirectory, "ops-log.jsonl");
        LoadTail();
    }

    /// <summary>재시작해도 관리자 화면에 이전 로그가 보이게, 파일 끝부분을 메모리로 읽는다.</summary>
    private void LoadTail()
    {
        if (_path is null || !File.Exists(_path)) return;
        IEnumerable<string> lines;
        try
        {
            lines = File.ReadLines(_path).TakeLast(MaxEntries).ToList();
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return; // 못 읽어도 서버는 뜬다.
        }

        foreach (var line in lines)
        {
            try
            {
                // 전원이 나가 반쪽 줄이 생겨도 그 줄만 건너뛴다(뒤의 새 기록·순번을 잃지 않게).
                if (JsonSerializer.Deserialize<OpsEntry>(line, Json) is not { } e) continue;
                _entries.AddLast(e);
                _seq = Math.Max(_seq, e.Seq);
            }
            catch (JsonException)
            {
            }
        }
    }

    /// <summary>테스트·도구용: 파일 없이 메모리에만.</summary>
    public static OpsLog InMemory() => new(null, TimeProvider.System);

    public void Info(string area, string message, string? session = null, string? job = null, string? detail = null)
        => Add(OpsLevels.Info, area, message, session, job, detail);

    public void Warn(string area, string message, string? session = null, string? job = null, string? detail = null)
        => Add(OpsLevels.Warn, area, message, session, job, detail);

    public void Error(string area, string message, string? session = null, string? job = null, string? detail = null)
        => Add(OpsLevels.Error, area, message, session, job, detail);

    public void Add(string level, string area, string message, string? session, string? job, string? detail)
    {
        lock (_gate)
        {
            var entry = new OpsEntry(++_seq, _clock.GetUtcNow(), level, Cut(area, 32)!, Cut(message, MaxText)!,
                Short(session), job, Cut(detail, MaxText * 3));
            _entries.AddLast(entry);
            while (_entries.Count > MaxEntries) _entries.RemoveFirst();
            Append(entry);
        }
    }

    /// <summary>after 이후 항목을 최신순으로. level/area/job이 있으면 거른다.</summary>
    public IReadOnlyList<OpsEntry> Query(long after, string? level, string? area, string? job, int limit)
    {
        lock (_gate)
        {
            return [.. _entries.Reverse()
                .Where(e => e.Seq > after
                    && (level is null || e.Level == level || (level == OpsLevels.Warn && e.Level == OpsLevels.Error))
                    && (area is null || e.Area == area)
                    && (job is null || e.Job == job))
                .Take(Math.Clamp(limit, 1, MaxEntries))];
        }
    }

    public long LastSeq { get { lock (_gate) return _seq; } }

    /// <summary>세션 ID는 앞 8자만 보여 준다(쿠키 토큰이 아니라 내부 ID지만 화면에 길 필요가 없다).</summary>
    public static string? Short(string? session) => session is { Length: > 8 } ? session[..8] : session;

    private static string? Cut(string? text, int max)
        => text is null ? null : text.Length <= max ? text : text[..max] + "…";

    private void Append(OpsEntry entry)
    {
        if (_path is null) return;
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_path)!);
            if (File.Exists(_path) && new FileInfo(_path).Length > MaxFileBytes)
            {
                File.Move(_path, _path + ".1", overwrite: true);
            }

            File.AppendAllText(_path, JsonSerializer.Serialize(entry, Json) + "\n");
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            // 디스크 문제로 로그를 못 써도 출력은 계속한다. 메모리 로그에는 남아 있다.
        }
    }
}

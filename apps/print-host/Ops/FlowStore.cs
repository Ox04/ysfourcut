using System.Text.Json;
using System.Text.RegularExpressions;

namespace YsFourcut.Host.Ops;

// 손님 한 회차(촬영 → 컷별 AI → 합성 → 출력)를 한 기록으로 묶는다. 관리자가 실패한 단계만 다시 한다.
// 기록은 보관함 날짜 폴더의 flow-{id}.json. 이미지는 보관함 파일 이름으로만 가리킨다.

public sealed record FlowImage(string Day, string Name);

public sealed class FlowCut
{
    public FlowImage? Photo { get; set; }
    public FlowImage? AiIn { get; set; }
    public FlowImage? AiOut { get; set; }
    public string? AiStyle { get; set; }
    /// <summary>null(안 함) / working / ok / error</summary>
    public string? AiStatus { get; set; }
    public string? AiError { get; set; }
    public double? AiSeconds { get; set; }
    public int AiTries { get; set; }
    public bool AiByAdmin { get; set; }
}

public sealed record FlowEvent(DateTimeOffset At, string Step, string Level, string Text, bool ByAdmin = false);

public sealed record FlowPrint(string JobId, DateTimeOffset At, bool ByAdmin);

public sealed class FlowRecord
{
    public required string Id { get; init; }
    public required string Day { get; init; }
    public required DateTimeOffset CreatedAt { get; init; }
    public DateTimeOffset UpdatedAt { get; set; }
    public string? Session { get; set; }
    public Dictionary<int, FlowCut> Cuts { get; init; } = [];
    /// <summary>부스가 합성에 쓴 설정(그림체·틀·밝기·문구·배치 등). 관리자 재합성에 그대로 쓴다.</summary>
    public JsonElement? ComposeSettings { get; set; }
    public string? ComposeStatus { get; set; }
    public string? ComposeError { get; set; }
    public List<FlowPrint> Prints { get; init; } = [];
    public List<FlowEvent> Events { get; init; } = [];
}

public sealed partial class FlowStore
{
    private const int MaxFlows = 300;
    private const int MaxEvents = 200;

    private static readonly JsonSerializerOptions Json = new(JsonSerializerDefaults.Web);

    private readonly object _gate = new();
    private readonly Dictionary<string, FlowRecord> _flows = [];
    private readonly ImageArchive _archive;
    private readonly TimeProvider _clock;
    private readonly OpsLog _ops;

    public FlowStore(ImageArchive archive, TimeProvider clock, OpsLog ops)
    {
        _archive = archive;
        _clock = clock;
        _ops = ops;
        // 가장 최근에 고친 회차부터(이름 순이 아니라 파일 시각 순) 300개만 메모리에 올린다.
        foreach (var path in archive.FindAll("flow-*.json").Select(x => x.Path)
                     .OrderByDescending(File.GetLastWriteTimeUtc).Take(MaxFlows))
        {
            try
            {
                if (JsonSerializer.Deserialize<FlowRecord>(File.ReadAllBytes(path), Json) is { } flow) _flows[flow.Id] = flow;
            }
            catch (Exception ex) when (ex is IOException or JsonException or UnauthorizedAccessException)
            {
                ops.Warn("flow", "깨진 회차 기록을 건너뜀", null, null, Path.GetFileName(path));
            }
        }
    }

    [GeneratedRegex(@"^[A-Za-z0-9\-]{8,64}$")]
    public static partial Regex IdPattern();

    public static bool IsValidId(string? id) => id is not null && IdPattern().IsMatch(id);

    /// <summary>관리자 목록: 보관함에서 지운 회차는 빼고 최근 것부터.</summary>
    public IReadOnlyList<FlowRecord> Recent(int limit)
    {
        lock (_gate)
        {
            foreach (var gone in _flows.Values.Where(f => _archive.FilePath(f.Day, FileName(f.Id)) is null).Select(f => f.Id).ToList())
            {
                _flows.Remove(gone);
            }

            return [.. _flows.Values.OrderByDescending(f => f.UpdatedAt).Take(limit).Select(Snapshot)];
        }
    }

    public FlowRecord? Find(string id)
    {
        lock (_gate) return _flows.TryGetValue(id, out var flow) ? Snapshot(flow) : null;
    }

    // 잠금 밖에서 직렬화해도 부스 갱신과 부딪치지 않게 복사본을 돌려준다.
    private static FlowRecord Snapshot(FlowRecord flow) =>
        JsonSerializer.Deserialize<FlowRecord>(JsonSerializer.SerializeToUtf8Bytes(flow, Json), Json)!;

    /// <summary>기록을 고치고 파일에 쓴다. 회차가 없으면 만든다.</summary>
    public FlowRecord Update(string id, string? session, Action<FlowRecord> change, string step, string level, string text, bool byAdmin = false)
    {
        lock (_gate)
        {
            var now = _clock.GetUtcNow();
            if (!_flows.TryGetValue(id, out var flow))
            {
                // 가장 오래된 회차부터 메모리에서 뺀다(파일은 보관함에 남음). 새 회차는 빼지 않게 넣기 전에 정리한다.
                while (_flows.Count >= MaxFlows) _flows.Remove(_flows.Values.MinBy(f => f.UpdatedAt)!.Id);
                flow = new FlowRecord { Id = id, Day = now.ToLocalTime().ToString("yyyy-MM-dd"), CreatedAt = now, UpdatedAt = now, Session = OpsLog.Short(session) };
                _flows[id] = flow;
            }

            change(flow);
            flow.UpdatedAt = now;
            flow.Events.Add(new FlowEvent(now, step, level, text, byAdmin));
            if (flow.Events.Count > MaxEvents) flow.Events.RemoveAt(0);
            _archive.WriteFixed(flow.Day, FileName(id), JsonSerializer.SerializeToUtf8Bytes(flow, Json));
            _ops.Add(level, "flow", $"[{step}] {text}", session, null, $"flow={id}");
            return flow;
        }
    }

    public FlowCut Cut(FlowRecord flow, int cut) => flow.Cuts.TryGetValue(cut, out var c) ? c : flow.Cuts[cut] = new FlowCut();

    private static string FileName(string id) => $"flow-{id}.json";
}

/// <summary>AI 변환 한 번: 보관함 저장 + 회차 기록. 부스 요청과 관리자 다시 하기가 같은 길을 쓴다.</summary>
public static class FlowStylize
{
    public static async Task<(byte[] Image, string Mime)> RunAsync(
        Stylize.StylizeService service, ImageArchive archive, FlowStore flows, string? session,
        string? flowId, int? cut, string styleId, byte[] photo, bool byAdmin, CancellationToken ct)
    {
        var tracked = FlowStore.IsValidId(flowId) && cut is >= 1 and <= 8;
        var label = tracked ? $"{cut}컷 AI({styleId})" : $"AI({styleId})";
        var saved = archive.Save(session, null, $"ai-{styleId}-in{(cut is null ? "" : "-c" + cut)}.jpg", photo);
        if (tracked)
        {
            flows.Update(flowId!, session, f =>
            {
                var c = flows.Cut(f, cut!.Value);
                c.AiStyle = styleId;
                c.AiStatus = "working";
                c.AiError = null;
                c.AiTries++;
                c.AiByAdmin = byAdmin;
                if (saved is { } s) c.AiIn = new FlowImage(s.Day, s.Name);
            }, "ai", OpsLevels.Info, $"{label} 시작", byAdmin);
        }

        var started = System.Diagnostics.Stopwatch.StartNew();
        try
        {
            var (image, mime) = await service.StylizeAsync(photo, styleId, ct);
            var output = archive.Save(session, null, $"ai-{styleId}-out{(cut is null ? "" : "-c" + cut)}.{(mime == "image/jpeg" ? "jpg" : "png")}", image);
            if (tracked)
            {
                flows.Update(flowId!, session, f =>
                {
                    var c = flows.Cut(f, cut!.Value);
                    c.AiStatus = "ok";
                    c.AiSeconds = Math.Round(started.Elapsed.TotalSeconds, 1);
                    if (output is { } o) c.AiOut = new FlowImage(o.Day, o.Name);
                }, "ai", OpsLevels.Info, $"{label} 완료 {started.Elapsed.TotalSeconds:0.0}초", byAdmin);
            }

            return (image, mime);
        }
        catch (Exception ex) when (tracked)
        {
            // 어떤 실패든 컷을 'working'에 남기지 않는다(관리자가 다시 할 수 있게).
            var reason = ex switch
            {
                OperationCanceledException => "취소됨(화면이 요청을 거둠)",
                Stylize.StylizeException => ex.Message,
                _ => $"예상 못 한 오류({ex.GetType().Name})",
            };
            flows.Update(flowId!, session, f =>
            {
                var c = flows.Cut(f, cut!.Value);
                c.AiStatus = "error";
                c.AiError = reason;
                c.AiSeconds = Math.Round(started.Elapsed.TotalSeconds, 1);
            }, "ai", OpsLevels.Warn, $"{label} 실패: {reason}", byAdmin);
            throw;
        }
    }
}

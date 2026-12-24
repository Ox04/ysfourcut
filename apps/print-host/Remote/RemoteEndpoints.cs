using System.Text.Json;
using YsFourcut.Host.Contracts;
using YsFourcut.Host.Security;

namespace YsFourcut.Host.Remote;

// 94번: 리모컨(토스 프론트·PC 브라우저) ↔ 노트북 부스. 부스 한 대 기준이라 세션과 상관없이 하나만 둔다.
// 명령은 메모리에만 두고, 부스는 자기가 처음 본 번호 이후만 실행한다(꺼져 있던 동안의 명령은 버린다).

public sealed record RemoteCommandRequest(int SchemaVersion, string? Command, string? Arg);

public sealed record RemoteCommand(long Seq, string Command, string? Arg, DateTimeOffset At);

public sealed record RemoteCommandsResponse(long Last, IReadOnlyList<RemoteCommand> Commands);

public sealed record RemoteStateRequest(int SchemaVersion, JsonElement State);

public sealed record RemoteStateResponse(bool BoothOnline, DateTimeOffset? UpdatedAt, JsonElement? State);

public sealed class RemoteHub(TimeProvider clock, Ops.OpsLog ops)
{
    public static readonly string[] Commands = ["start", "demo", "print", "retake", "home", "style", "share"];
    private const int MaxCommands = 50;
    private const int MaxStateBytes = 8 * 1024;
    private static readonly TimeSpan OnlineWindow = TimeSpan.FromSeconds(5);

    private readonly object _gate = new();
    private readonly LinkedList<RemoteCommand> _commands = new();
    private long _seq;
    private JsonElement? _state;
    private DateTimeOffset? _updatedAt;

    public RemoteCommand Push(string command, string? arg)
    {
        lock (_gate)
        {
            var c = new RemoteCommand(++_seq, command, arg, clock.GetUtcNow());
            var step = _state is { } s && s.TryGetProperty("step", out var st) ? st.GetString() : "?";
            ops.Info("remote", $"리모컨 명령 {command}{(arg is null ? "" : " " + arg)} (부스 단계 {step})");
            _commands.AddLast(c);
            while (_commands.Count > MaxCommands) _commands.RemoveFirst();
            return c;
        }
    }

    public RemoteCommandsResponse After(long after)
    {
        lock (_gate)
        {
            // after<0: 지금 번호만 알려 준다(부스가 처음 붙을 때).
            return after < 0
                ? new RemoteCommandsResponse(_seq, [])
                : new RemoteCommandsResponse(_seq, [.. _commands.Where(c => c.Seq > after)]);
        }
    }

    public bool TrySetState(JsonElement state)
    {
        if (state.ValueKind != JsonValueKind.Object || state.GetRawText().Length > MaxStateBytes) return false;
        lock (_gate)
        {
            var now = clock.GetUtcNow();
            if (_updatedAt is not { } before || now - before >= OnlineWindow) ops.Info("remote", "부스 화면 연결됨(리모컨 사용 가능)");
            var oldStep = _state is { } o && o.TryGetProperty("step", out var os) ? os.GetString() : null;
            var newStep = state.TryGetProperty("step", out var ns) ? ns.GetString() : null;
            if (oldStep != newStep) ops.Info("booth", $"부스 단계 {oldStep ?? "-"} → {newStep}");
            _state = state.Clone();
            _updatedAt = now;
            return true;
        }
    }

    public RemoteStateResponse State()
    {
        lock (_gate)
        {
            var online = _updatedAt is { } at && clock.GetUtcNow() - at < OnlineWindow;
            return new RemoteStateResponse(online, _updatedAt, _state);
        }
    }
}

public static class RemoteEndpoints
{
    public static void MapRemoteEndpoints(this WebApplication app)
    {
        app.MapPost("/api/remote/commands", (RemoteCommandRequest? request, RemoteHub hub) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            if (request.Command is not { } command || !RemoteHub.Commands.Contains(command)
                || (request.Arg?.Length ?? 0) > 64)
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "알 수 없는 리모컨 명령입니다.");
            }

            return Results.Ok(hub.Push(command, request.Arg));
        }).RequireLocalSession();

        app.MapGet("/api/remote/commands", (long? after, RemoteHub hub) => Results.Ok(hub.After(after ?? -1)))
            .RequireLocalSession();

        app.MapPut("/api/remote/state", (RemoteStateRequest? request, RemoteHub hub) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            return hub.TrySetState(request.State)
                ? Results.NoContent()
                : ApiResults.Error(400, ErrorCodes.ValidationFailed, "부스 상태는 8KB 이하 객체여야 합니다.");
        }).RequireLocalSession();

        app.MapGet("/api/remote/state", (RemoteHub hub) => Results.Ok(hub.State())).RequireLocalSession();
    }
}

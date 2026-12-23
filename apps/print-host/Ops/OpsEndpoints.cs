using YsFourcut.Host.Artifacts;
using YsFourcut.Host.Contracts;
using YsFourcut.Host.Jobs;
using YsFourcut.Host.Platform;
using YsFourcut.Host.Printing;
using YsFourcut.Host.Profiles;
using YsFourcut.Host.Rendering;
using YsFourcut.Host.Security;

namespace YsFourcut.Host.Ops;

// 95번: 운영 로그·작업 상세·관리자 복구. 모두 같은 PC의 로컬 세션에서만(관리자 전용 인증은 없음, 로컬 전용).

public sealed record ClientLogRequest(int SchemaVersion, string? Level, string? Area, string? Message, string? Detail);

public sealed record OpsLogResponse(long Last, IReadOnlyList<OpsEntry> Entries);

public sealed record AdminJobDetail(
    string ClientJobId,
    string Session,
    string Origin,
    string? ReprintOf,
    string PrinterMode,
    string State,
    string? FailureCode,
    string? FailureMessage,
    DateTimeOffset CreatedAt,
    DateTimeOffset UpdatedAt,
    string ProfileId,
    string ProfileRevision,
    int? WidthDots,
    int? HeightDots,
    bool CanReprint,
    DateTimeOffset BitmapExpiresAt,
    IReadOnlyList<string> Artifacts,
    string? AdminNote,
    IReadOnlyList<JobStep> History);

public sealed record AdminReprintRequest(int SchemaVersion, string? Target);

public sealed record AdminNoteRequest(int SchemaVersion, string? Note);

public sealed record PhotoUploadRequest(int SchemaVersion, string? Label, string? ImageBase64, string? FlowId = null, int? Cut = null);

public sealed record FlowReportRequest(
    int SchemaVersion, string? Step, string? Status, string? Message, System.Text.Json.JsonElement? Settings, string? JobId, bool ByAdmin = false);

public sealed record AdminFlowStylizeRequest(int SchemaVersion, string? StyleId);

public sealed record FlowPrintView(string JobId, DateTimeOffset At, bool ByAdmin, string? State, string? FailureMessage, bool CanReprint);

public sealed record AdminFlowView(FlowRecord Flow, IReadOnlyList<FlowPrintView> Prints);

public sealed record ArchiveDeleteRequest(int SchemaVersion, string? Day, string? Name);

public sealed record AdminSessionView(string Session, DateTimeOffset CreatedAt, DateTimeOffset LastSeen, int Jobs, int Artifacts);

public static class OpsEndpoints
{
    private static readonly string[] Kinds = [ArtifactKinds.Content, ArtifactKinds.Paper, ArtifactKinds.Appearance];

    public static void MapOpsEndpoints(this WebApplication app)
    {
        // 가짜 프린터 창이 1초마다 묻는다: after 다음의 화면 출력들(순번·작업 번호). 이미지는 관리자 결과 API로 받는다.
        // after 없이 물으면 지금 순번만 준다(창을 연 순간 이전 출력은 다시 내지 않는다).
        app.MapGet("/api/printer/feed", (long? after, PrinterFeed feed) =>
        {
            var (seq, items) = feed.After(after ?? long.MaxValue);
            return Results.Ok(new { seq, jobs = items.Select(i => new { seq = i.Seq, clientJobId = i.JobId }) });
        }).RequireLocalSession();

        // 손님 화면·리모컨에서 난 오류(촬영 실패, AI 변환 실패, 화면 예외 등). 글자만 받는다.
        app.MapPost("/api/ops/client-log", (ClientLogRequest? request, HttpContext context, OpsLog ops) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version || !OpsLevels.IsValid(request.Level)
                || string.IsNullOrWhiteSpace(request.Message) || string.IsNullOrWhiteSpace(request.Area))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "level(info|warn|error), area, message가 필요합니다.");
            }

            ops.Add(request.Level!, "web:" + request.Area, request.Message!, context.GetLocalSession().SessionId, null, request.Detail);
            return Results.NoContent();
        }).RequireLocalSession();

        // 손님 화면이 찍은 원본 컷(JPEG). 운영자 요청으로 보관함에 남긴다.
        app.MapPost("/api/ops/photo", (PhotoUploadRequest? request, HttpContext context, ImageArchive archive, FlowStore flows) =>
        {
            byte[] photo;
            try
            {
                photo = Convert.FromBase64String(request?.ImageBase64 ?? string.Empty);
            }
            catch (FormatException)
            {
                photo = [];
            }

            // JPEG(FF D8)만, 700KB 이하.
            if (request?.SchemaVersion != ApiSchema.Version || photo.Length is < 3 or > 700 * 1024 || photo[0] != 0xFF || photo[1] != 0xD8)
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "700KB 이하 JPEG 사진이 필요합니다.");
            }

            var session = context.GetLocalSession().SessionId;
            var saved = archive.Save(session, null, $"{request.Label ?? "photo"}.jpg", photo);
            if (FlowStore.IsValidId(request.FlowId) && request.Cut is >= 1 and <= 8 && saved is { } s)
            {
                flows.Update(request.FlowId!, session, f => flows.Cut(f, request.Cut.Value).Photo = new FlowImage(s.Day, s.Name),
                    "shot", OpsLevels.Info, $"{request.Cut}컷 촬영");
            }

            return Results.NoContent();
        }).RequireLocalSession();

        // 부스(또는 관리자 재합성)가 합성·출력 단계를 알린다.
        app.MapPost("/api/flows/{id}/report", (string id, FlowReportRequest? request, HttpContext context, FlowStore flows) =>
        {
            if (!FlowStore.IsValidId(id) || request?.SchemaVersion != ApiSchema.Version
                || request.Step is not ("start" or "compose" or "print" or "end")
                || request.Status is not ("ok" or "error" or "info")
                || (request.Message?.Length ?? 0) > 500
                || (request.Settings is { } st && st.GetRawText().Length > 4096)
                || (request.JobId is { } j && !Guid.TryParse(j, out _)))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "step·status가 올바르지 않거나 값이 너무 깁니다.");
            }

            var level = request.Status == "error" ? OpsLevels.Error : OpsLevels.Info;
            var text = request.Message ?? $"{request.Step} {request.Status}";
            flows.Update(id, context.GetLocalSession().SessionId, f =>
            {
                if (request.Step == "compose")
                {
                    f.ComposeStatus = request.Status;
                    f.ComposeError = request.Status == "error" ? request.Message : null;
                    if (request.Settings is { } settings) f.ComposeSettings = settings.Clone();
                }

                if (request.Step == "print" && request.JobId is { } job && f.Prints.All(p => p.JobId != job))
                {
                    f.Prints.Add(new FlowPrint(job, DateTimeOffset.UtcNow, request.ByAdmin));
                }
            }, request.Step!, level, text, request.ByAdmin);
            return Results.NoContent();
        }).RequireLocalSession();

        app.MapGet("/api/admin/flows", (int? limit, FlowStore flows, PrintJobManager jobs, PrintJobRecordStore records) =>
            Results.Ok(flows.Recent(Math.Clamp(limit ?? 30, 1, 200)).Select(f => new AdminFlowView(f, [.. f.Prints.Select(p =>
            {
                var job = jobs.FindAny(p.JobId);
                if (job is not null) return new FlowPrintView(p.JobId, p.At, p.ByAdmin, job.State, job.FailureMessage, job.Bitmap is not null);
                // 서버를 다시 켠 뒤에는 메모리에 없다. 디스크 작업 기록으로 마지막 상태를 보여 준다.
                var record = Guid.TryParse(p.JobId, out _) ? records.TryRead(p.JobId) : null;
                return new FlowPrintView(p.JobId, p.At, p.ByAdmin, record?.State, record?.FailureCode, false);
            })])).ToList())).RequireLocalSession();

        // 관리자: 이 컷만 AI 다시(보관함의 AI 입력, 없으면 원본 컷으로). 유료 호출이므로 관리자가 누를 때만.
        app.MapPost("/api/admin/flows/{id}/cuts/{cut:int}/stylize", async (
            string id, int cut, AdminFlowStylizeRequest? request, HttpContext context, FlowStore flows, ImageArchive archive,
            Stylize.StylizeService service, CancellationToken ct) =>
        {
            var flow = flows.Find(id);
            if (flow is null || request?.SchemaVersion != ApiSchema.Version || !flow.Cuts.TryGetValue(cut, out var c))
            {
                return ApiResults.Error(404, ErrorCodes.ArtifactNotFound, "그 회차·컷을 찾지 못했어요.");
            }

            var styleId = request.StyleId ?? c.AiStyle;
            var source = c.AiIn ?? c.Photo;
            var photo = source is null ? null : archive.Read(source.Day, source.Name);
            if (styleId is null || Stylize.StylizeService.Presets.All(p => p.Id != styleId))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, $"'{styleId}'는 없는 그림체예요. 그림체를 골라 주세요.");
            }

            if (photo is null)
            {
                return ApiResults.Error(409, ErrorCodes.ArtifactNotFound, "보관함에 이 컷 사진이 없어요(지웠거나 저장 실패).");
            }

            try
            {
                await FlowStylize.RunAsync(service, archive, flows, context.GetLocalSession().SessionId, id, cut, styleId, photo, byAdmin: true, ct);
                return Results.Ok(flows.Find(id));
            }
            catch (Stylize.StylizeException ex)
            {
                return ApiResults.Error(ex.StatusCode, ex.Code, ex.Message);
            }
        }).RequireLocalSession();

        app.MapGet("/api/admin/archive", (ImageArchive archive) =>
            Results.Ok(new { root = archive.Root, days = archive.Days() })).RequireLocalSession();

        app.MapGet("/api/admin/archive/{day}", (string day, ImageArchive archive) =>
            archive.Files(day) is { } files ? Results.Ok(files) : ApiResults.Error(404, ErrorCodes.ArtifactNotFound, "그 날짜 보관함이 없어요."))
            .RequireLocalSession();

        app.MapGet("/api/admin/archive/{day}/{name}", (string day, string name, ImageArchive archive) =>
        {
            var bytes = archive.Read(day, name);
            if (bytes is null) return ApiResults.Error(404, ErrorCodes.ArtifactNotFound, "파일이 없어요(방금 지웠을 수 있어요).");
            var type = Path.GetExtension(name) switch { ".png" => "image/png", ".jpg" => "image/jpeg", _ => "application/json" };
            return Results.File(bytes, type, name);
        }).RequireLocalSession();

        // day 없음 = 전체, name 없음 = 그 날짜 전체.
        app.MapDelete("/api/admin/archive", ([Microsoft.AspNetCore.Mvc.FromBody] ArchiveDeleteRequest? request, ImageArchive archive, OpsLog ops) =>
        {
            if (request?.SchemaVersion != ApiSchema.Version || (request.Day is null && request.Name is not null))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "schemaVersion과 day(선택), name(선택)을 보내 주세요.");
            }

            var (count, failed) = archive.Delete(request.Day, request.Name);
            var what = $"{request.Day ?? "전체"}{(request.Name is null ? "" : "/" + request.Name)}";
            if (failed.Count > 0) ops.Warn("admin", $"보관함 삭제 {count}개, 못 지움 {failed.Count}개 ({what})", null, null, string.Join(", ", failed.Take(10)));
            else ops.Info("admin", $"보관함 삭제 {count}개 ({what})");
            return Results.Ok(new { deleted = count, failed });
        }).RequireLocalSession();

        // 보관함의 비트맵으로 다시 출력(서버를 다시 켠 뒤에도 가능). 관리자가 누를 때만.
        app.MapPost("/api/admin/archive/{day}/{name}/reprint", (
            string day, string name, AdminReprintRequest? request, HttpContext context, ImageArchive archive,
            PrintJobManager jobs, PrinterProfileStore store, FakePrinterSwitch fake, HostInfo host,
            InMemoryReceiptArtifactStore artifacts, OpsLog ops) =>
        {
            var bytes = name.Contains("_bitmap-") && name.EndsWith(".json") ? archive.Read(day, name) : null;
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            if (bytes is null)
            {
                return ApiResults.Error(404, ErrorCodes.ArtifactNotFound, "보관함에 그 비트맵이 없어요.");
            }

            if (ImageArchive.ReadBitmap(bytes) is not { } bitmap)
            {
                return ApiResults.Error(409, ErrorCodes.ArtifactNotFound, "보관함 비트맵 파일이 깨져 있어요(잘림·수정). 회차에서 다시 합성해 주세요.");
            }

            return Reprint(bitmap, name, context.GetLocalSession().SessionId, request, jobs, store, fake, host, artifacts, ops);
        }).RequireLocalSession();

        app.MapGet("/api/admin/logs", (long? after, string? level, string? area, string? job, int? limit, OpsLog ops) =>
            Results.Ok(new OpsLogResponse(ops.LastSeq, ops.Query(after ?? 0, level, area, job, limit ?? 300))))
            .RequireLocalSession();

        app.MapGet("/api/admin/jobs", (PrintJobManager jobs, InMemoryReceiptArtifactStore artifacts) =>
            Results.Ok(jobs.Recent().Select(j => Detail(j, artifacts)).ToList())).RequireLocalSession();

        app.MapGet("/api/admin/jobs/{id}/artifacts/{kind}", (string id, string kind, PrintJobManager jobs, InMemoryReceiptArtifactStore artifacts) =>
        {
            var job = jobs.FindAny(id);
            if (job is null || !Kinds.Contains(kind))
            {
                return ApiResults.Error(404, ErrorCodes.ArtifactNotFound, "작업이나 이미지 종류를 찾지 못했습니다.");
            }

            return artifacts.TryGet(job.SessionId, id, kind, out var entry) == ArtifactLookup.Found
                ? Results.File(entry!.Bytes, "image/png", $"ysfourcut-{id[..8]}-{kind}.png")
                : ApiResults.Error(410, ErrorCodes.ArtifactExpired,
                    "서버 결과 이미지가 이미 지워졌어요(보관 시간 만료·손님이 처음으로). '다시 그리기'로 새로 만들 수 있어요.");
        }).RequireLocalSession();

        // 관리자 다시 출력: 같은 최종 비트맵으로 **새 작업 번호**를 만든다. 자동이 아니라 관리자가 누를 때만.
        // target: current(지금 스위치) / physical(종이) / virtual(화면만, 이미지 다시 그리기)
        app.MapPost("/api/admin/jobs/{id}/reprint", (
            string id, AdminReprintRequest? request, PrintJobManager jobs, PrinterProfileStore store,
            FakePrinterSwitch fake, HostInfo host, InMemoryReceiptArtifactStore artifacts, OpsLog ops) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            var job = jobs.FindAny(id);
            if (job?.Bitmap is not { } bitmap)
            {
                return ApiResults.Error(410, ErrorCodes.ArtifactExpired,
                    $"메모리에 비트맵이 없어요(보관 {PrintJobManager.BitmapRetention.TotalMinutes:0}분 지남·서버 재시작). 보관함에서 다시 출력하세요.");
            }

            return Reprint(bitmap, id, job.SessionId, request, jobs, store, fake, host, artifacts, ops);
        }).RequireLocalSession();

        app.MapPut("/api/admin/jobs/{id}/note", (string id, AdminNoteRequest? request, PrintJobManager jobs) =>
        {
            var job = jobs.FindAny(id);
            if (job is null || request is null || (request.Note?.Length ?? 0) > 200)
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "작업이 없거나 메모가 200자를 넘어요.");
            }

            jobs.SetNote(job, string.IsNullOrWhiteSpace(request.Note) ? null : request.Note.Trim());
            return Results.NoContent();
        }).RequireLocalSession();

        app.MapGet("/api/admin/sessions", (SessionStore sessions, PrintJobManager jobs, InMemoryReceiptArtifactStore artifacts) =>
        {
            var all = jobs.Recent();
            return Results.Ok(sessions.All().Select(s => new AdminSessionView(
                OpsLog.Short(s.SessionId)!, s.CreatedAtUtc, s.LastSeenUtc,
                all.Count(j => j.SessionId == s.SessionId), artifacts.CountForSession(s.SessionId))).ToList());
        }).RequireLocalSession();
    }

    private static IResult Reprint(
        DecodedBitmap bitmap, string source, string sessionId, AdminReprintRequest request, PrintJobManager jobs,
        PrinterProfileStore store, FakePrinterSwitch fake, HostInfo host, InMemoryReceiptArtifactStore artifacts, OpsLog ops)
    {
            PrinterMode? force = request.Target switch
            {
                "physical" => PrinterMode.Physical,
                "virtual" => PrinterMode.Virtual,
                null or "current" => null,
                _ => (PrinterMode?)(object?)null,
            };
            if (request.Target is not (null or "current" or "physical" or "virtual"))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "target은 current, physical, virtual 중 하나예요.");
            }
            if (force is not null && !fake.Available && force != host.Mode)
            {
                return ApiResults.Error(409, ErrorCodes.ValidationFailed, $"이 서버는 {host.Mode.ToApiValue()} 모드로만 출력할 수 있어요.");
            }

            var profile = store.Active;
            if (bitmap.WidthDots > profile.Paper.ContentWidthDots)
            {
                return ApiResults.Error(409, ErrorCodes.ProfileChanged,
                    $"지금 프로필 폭({profile.Paper.ContentWidthDots}dot)보다 비트맵({bitmap.WidthDots}dot)이 넓어요.");
            }

            if (bitmap.HeightDots > profile.Limits.MaxContentHeightDots)
            {
                return ApiResults.Error(409, ErrorCodes.ProfileChanged,
                    $"비트맵 길이({bitmap.HeightDots}dot)가 지금 프로필 한도({profile.Limits.MaxContentHeightDots}dot)를 넘어요.");
            }

            var newId = Guid.NewGuid().ToString();
            var submission = jobs.Submit(sessionId, newId, bitmap, profile, out var error, force, "admin", source);
            if (submission is null)
            {
                return ApiResults.Error(error!.StatusCode, error.Code, error.Message, error.Details);
            }

            ops.Info("admin", $"관리자가 다시 출력({request.Target ?? "current"})", sessionId, newId, $"원본 {source}");
            return Results.Ok(Detail(submission.Job, artifacts));
    }

    private static AdminJobDetail Detail(PrintJob j, InMemoryReceiptArtifactStore artifacts) => new(
        j.ClientJobId,
        OpsLog.Short(j.SessionId)!,
        j.Origin,
        j.ReprintOf,
        j.PrinterMode,
        j.State,
        j.FailureCode,
        j.FailureMessage,
        j.CreatedAtUtc,
        j.UpdatedAtUtc,
        j.ProfileSnapshot.ProfileId,
        j.ProfileSnapshot.Revision,
        j.Bitmap?.WidthDots,
        j.Bitmap?.HeightDots,
        j.Bitmap is not null,
        j.BitmapExpiresAtUtc,
        [.. artifacts.Describe(j.SessionId, j.ClientJobId).Select(a => a.Kind)],
        j.AdminNote,
        [.. j.History]);
}

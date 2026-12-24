using YsFourcut.Host.Contracts;
using YsFourcut.Host.Jobs;
using YsFourcut.Host.Ops;
using YsFourcut.Host.Platform;
using YsFourcut.Host.Printing;
using YsFourcut.Host.Profiles;
using YsFourcut.Host.Security;

namespace YsFourcut.Host.Stylize;

public sealed record StyleView(string Id, string Name, string Summary);

public sealed record StylizeInfoResponse(int SchemaVersion, bool Enabled, bool Ready, IReadOnlyList<StyleView> Styles);

public sealed record StylizeRequest(int SchemaVersion, string? StyleId, string? ImageBase64, string? FlowId = null, int? Cut = null);

public sealed record StylizeResponse(int SchemaVersion, string StyleId, string MimeType, string ImageBase64);

public sealed record AdminStyleView(string Id, string Name, string Summary, string Prompt, string DefaultPrompt);

public sealed record AdminJobView(string ClientJobId, string State, DateTimeOffset CreatedAt, string? FailureCode, string? FailureMessage);

public sealed record AdminStatusResponse(
    int SchemaVersion,
    string PrinterMode,
    string ProfileName,
    string HostInstanceId,
    string Provider,
    bool KeyPresent,
    bool Enabled,
    string Model,
    string Quality,
    IReadOnlyList<string> Qualities,
    string BasePrompt,
    string DefaultBasePrompt,
    IReadOnlyList<AdminStyleView> Styles,
    IReadOnlyList<StylizeEvent> Events,
    IReadOnlyList<AdminJobView> Jobs,
    bool FakePrinterAvailable,
    bool FakePrinter,
    StylizeUsage Usage);

public sealed record AdminPrinterUpdate(int SchemaVersion, bool Fake);

/// <summary>바꿀 값만 보낸다. 프롬프트에 null이나 빈 문자열을 보내면 기본값으로 되돌린다.</summary>
public sealed record AdminStylizeUpdate(
    int SchemaVersion,
    bool? Enabled,
    string? Model,
    string? Quality,
    string? BasePrompt,
    IReadOnlyDictionary<string, string?>? StylePrompts);

public static class StylizeEndpoints
{
    // 1MB 요청 상한 안에서 base64 사진 한 장(약 700KB)까지 받는다.
    private const int MaxPhotoBytes = 700 * 1024;

    private static readonly string[] CustomerStyles = ["mascot"];

    public static void MapStylizeEndpoints(this IEndpointRouteBuilder app)
    {
        // 손님 화면(웹 부스·토스 프론트)이 고를 수 있는 그림체 목록과 켜짐 여부.
        // 지금은 말랑 마스코트만 손님에게 연다(사용자 결정). 나머지는 관리자 실험실·복구에서만 쓴다.
        // ponytail: 고정 목록. 그림체마다 켜고 끄는 관리자 토글이 필요해지면 StylizeSettings로 옮긴다.
        app.MapGet("/api/stylize", (StylizeService service) => Results.Ok(new StylizeInfoResponse(
            ApiSchema.Version,
            service.Settings.Enabled,
            service.Settings.Enabled && service.KeyPresent,
            [.. StylizeService.Presets.Where(p => CustomerStyles.Contains(p.Id)).Select(p => new StyleView(p.Id, p.Name, p.Summary))]))).RequireLocalSession();

        app.MapPost("/api/stylize", async (StylizeRequest? request, StylizeService service, HttpContext context, ImageArchive archive, FlowStore flows, CancellationToken ct) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            byte[] photo;
            try
            {
                photo = Convert.FromBase64String(request.ImageBase64 ?? string.Empty);
            }
            catch (FormatException)
            {
                photo = [];
            }

            if (photo.Length == 0 || photo.Length > MaxPhotoBytes || string.IsNullOrEmpty(request.StyleId))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "styleId와 JPEG 사진(700KB 이하)이 필요합니다.");
            }

            try
            {
                var (image, mime) = await FlowStylize.RunAsync(service, archive, flows, context.GetLocalSession().SessionId,
                    request.FlowId, request.Cut, request.StyleId, photo, byAdmin: false, ct);
                return Results.Ok(new StylizeResponse(ApiSchema.Version, request.StyleId, mime, Convert.ToBase64String(image)));
            }
            catch (StylizeException ex)
            {
                return ApiResults.Error(ex.StatusCode, ex.Code, ex.Message);
            }
        }).RequireLocalSession();

        app.MapGet("/api/admin/status", (
            StylizeService service, PrintJobManager jobs, PrinterProfileStore profiles, HostInfo host, FakePrinterSwitch fake) =>
            Results.Ok(BuildStatus(service, jobs, profiles, host, fake))).RequireLocalSession();

        app.MapPut("/api/admin/stylize", (
            AdminStylizeUpdate? update, StylizeService service, PrintJobManager jobs, PrinterProfileStore profiles, HostInfo host, FakePrinterSwitch fake) =>
        {
            if (update is null || update.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            var current = service.Settings;
            if (update.Quality is { } q && !StylizeService.Qualities.Contains(q))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "quality는 low, medium, high 중 하나입니다.");
            }

            var prompts = new Dictionary<string, string>(current.StylePrompts ?? new Dictionary<string, string>());
            foreach (var (id, text) in update.StylePrompts ?? new Dictionary<string, string?>())
            {
                if (StylizeService.Presets.All(p => p.Id != id))
                {
                    return ApiResults.Error(400, ErrorCodes.ValidationFailed, $"알 수 없는 그림체: {id}");
                }

                if (string.IsNullOrWhiteSpace(text)) prompts.Remove(id); else prompts[id] = text.Trim();
            }

            var basePrompt = update.BasePrompt is null ? current.BasePrompt
                : string.IsNullOrWhiteSpace(update.BasePrompt) ? null : update.BasePrompt.Trim();
            service.Save(new StylizeSettings(
                update.Enabled ?? current.Enabled,
                string.IsNullOrWhiteSpace(update.Model) ? current.Model : update.Model.Trim(),
                update.Quality ?? current.Quality,
                basePrompt,
                prompts));
            return Results.Ok(BuildStatus(service, jobs, profiles, host, fake));
        }).RequireLocalSession();

        app.MapDelete("/api/admin/usage", (
            StylizeService service, PrintJobManager jobs, PrinterProfileStore profiles, HostInfo host, FakePrinterSwitch fake) =>
        {
            service.ResetUsage();
            return Results.Ok(BuildStatus(service, jobs, profiles, host, fake));
        }).RequireLocalSession();

        // 가짜 프린터: 실물 모드에서만 켤 수 있다. 메모리에만 두므로 서버를 다시 켜면 실물로 돌아간다.
        app.MapPut("/api/admin/printer", (
            AdminPrinterUpdate? update, StylizeService service, PrintJobManager jobs, PrinterProfileStore profiles, HostInfo host, FakePrinterSwitch fake, OpsLog ops) =>
        {
            if (update is null || update.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            if (!fake.Available)
            {
                return ApiResults.Error(409, ErrorCodes.ValidationFailed, "가상 모드 서버에서는 이미 가짜 프린터로만 출력합니다.");
            }

            try
            {
                fake.On = update.Fake;
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                ops.Error("admin", "가짜 프린터 설정을 저장하지 못해 바꾸지 않았어요(설정 폴더 권한·디스크 확인).", null, null, ex.Message);
                return ApiResults.Error(500, ErrorCodes.InternalError, "가짜 프린터 설정 파일을 쓰지 못해 그대로 두었어요. 설정 폴더 권한·디스크를 확인하세요.");
            }

            ops.Info("admin", update.Fake ? "가짜 프린터 켬(종이 대신 화면)" : "가짜 프린터 끔(실물 출력)");
            return Results.Ok(BuildStatus(service, jobs, profiles, host, fake));
        }).RequireLocalSession();
    }

    private static AdminStatusResponse BuildStatus(
        StylizeService service, PrintJobManager jobs, PrinterProfileStore profiles, HostInfo host, FakePrinterSwitch fake)
    {
        var settings = service.Settings;
        return new AdminStatusResponse(
            ApiSchema.Version,
            host.Mode.ToApiValue(),
            profiles.Active.DisplayName,
            host.InstanceId,
            service.Provider,
            service.KeyPresent,
            settings.Enabled,
            settings.Model,
            settings.Quality,
            StylizeService.Qualities,
            service.BasePrompt,
            StylizeService.DefaultBasePrompt,
            [.. StylizeService.Presets.Select(p => new AdminStyleView(p.Id, p.Name, p.Summary, service.StylePrompt(p), p.DefaultPrompt))],
            service.Events,
            [.. jobs.Recent().Take(20).Select(j => new AdminJobView(j.ClientJobId, j.State, j.CreatedAtUtc, j.FailureCode, j.FailureMessage))],
            fake.Available,
            fake.On,
            service.Usage);
    }
}

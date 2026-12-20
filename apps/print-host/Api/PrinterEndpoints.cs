using YsFourcut.Host.Contracts;
using YsFourcut.Host.Jobs;
using YsFourcut.Host.Platform;
using YsFourcut.Host.Printing;
using YsFourcut.Host.Profiles;
using YsFourcut.Host.Security;

namespace YsFourcut.Host.Api;

public static class PrinterEndpoints
{
    public static void MapPrinterEndpoints(this IEndpointRouteBuilder app)
    {
        // virtual 모드에서는 가상 프리셋만 반환한다. Windows 프린터 열거를 호출하지 않는다.
        app.MapGet("/api/printers", (PrinterProfileStore store, HostInfo host) =>
        {
            var verification = store.Verification;
            var selectedId = store.SelectedProfileId;

            return Results.Ok(new PrintersResponse(
                SchemaVersion: ApiSchema.Version,
                PrinterMode: host.Mode.ToApiValue(),
                OsQueryPerformed: false,
                Printers:
                [
                    .. store.ListProfiles()
                        .Select(p => ProfileViewMapper.ToView(p, verification, p.ProfileId == selectedId)),
                ]));
        }).RequireLocalSession();

        app.MapGet("/api/printer-profile", (PrinterProfileStore store, HostInfo host, ServiceLimits limits) =>
            Results.Ok(BuildProfileResponse(store, host, limits))).RequireLocalSession();

        app.MapPut("/api/printer-profile", (
            UpdatePrinterProfileRequest? request,
            PrinterProfileStore store,
            HostInfo host,
            ServiceLimits limits) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(
                    StatusCodes.Status400BadRequest,
                    ErrorCodes.SchemaVersionUnsupported,
                    $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            if (string.IsNullOrWhiteSpace(request.ProfileId) || string.IsNullOrWhiteSpace(request.ExpectedRevision))
            {
                return ApiResults.Error(
                    StatusCodes.Status400BadRequest,
                    ErrorCodes.ValidationFailed,
                    "profileId와 expectedRevision이 필요합니다.",
                    new Dictionary<string, object?> { ["field"] = "profileId|expectedRevision" });
            }

            if (!store.TryUpdate(request.ProfileId, request.ExpectedRevision, request.CutStyle, out _, out var error))
            {
                var status = error!.Code switch
                {
                    ErrorCodes.PrinterNotFound => StatusCodes.Status404NotFound,
                    ErrorCodes.ProfileChanged => StatusCodes.Status409Conflict,
                    _ => StatusCodes.Status400BadRequest,
                };

                return ApiResults.Error(status, error.Code, error.Message, error.Details);
            }

            return Results.Ok(BuildProfileResponse(store, host, limits));
        }).RequireLocalSession();

        // 테스트 인쇄(/api/printer-tests)는 PrintJobEndpoints에 있다. 같은 작업 관리자를 쓴다.
        app.MapPost("/api/printer-profile/verify", (
            VerifyPrinterProfileRequest? request,
            HttpContext context,
            PrinterProfileStore store,
            PrintJobManager jobs,
            HostInfo host,
            ServiceLimits limits,
            TimeProvider clock) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(
                    StatusCodes.Status400BadRequest,
                    ErrorCodes.SchemaVersionUnsupported,
                    $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }

            if (host.Mode != PrinterMode.Physical)
            {
                return ApiResults.Error(
                    StatusCodes.Status409Conflict,
                    ErrorCodes.ProfileKindMismatch,
                    "가상 모드에서는 실물 검증을 기록하지 않습니다.");
            }

            if (request.PaperConfirmed != true || string.IsNullOrWhiteSpace(request.TestJobId))
            {
                return ApiResults.Error(
                    StatusCodes.Status400BadRequest,
                    ErrorCodes.ValidationFailed,
                    "testJobId와 종이 확인(paperConfirmed=true)이 필요합니다.");
            }

            var active = store.Active;
            var job = jobs.Find(context.GetLocalSession().SessionId, request.TestJobId);

            // 종이까지 확인할 수 있는 작업은 이번 실행에서 프린터로 다 보낸(submitted) 테스트 작업뿐이다.
            if (job is null || job.RestoredFromRecord || job.State != PrintJobStates.Submitted ||
                !string.Equals(job.ProfileSnapshot.Revision, active.Revision, StringComparison.Ordinal) ||
                !string.Equals(request.ProfileRevision, active.Revision, StringComparison.Ordinal))
            {
                return ApiResults.Error(
                    StatusCodes.Status409Conflict,
                    ErrorCodes.ProfileChanged,
                    "현재 프로필 revision으로 프린터에 보낸 테스트 작업이 아닙니다.",
                    new Dictionary<string, object?> { ["currentRevision"] = active.Revision });
            }

            store.RecordVerification(active.Revision, job.ClientJobId, clock.GetUtcNow());
            return Results.Ok(BuildProfileResponse(store, host, limits));
        }).RequireLocalSession();
    }

    private static PrinterProfileResponse BuildProfileResponse(
        PrinterProfileStore store,
        HostInfo host,
        ServiceLimits limits)
    {
        var active = store.Active;
        return new PrinterProfileResponse(
            SchemaVersion: ApiSchema.Version,
            PrinterMode: host.Mode.ToApiValue(),
            Profile: ProfileViewMapper.ToView(active, store.Verification, isSelected: true),
            ServiceLimits: ProfileViewMapper.ToView(limits));
    }
}

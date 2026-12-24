// YS Fourcut print-host.
// 01번: WSL 실행 뼈대. 02번: API 계약·프로필·로컬 인증 경계.
// 렌더러/작업 큐/실제 인쇄는 03번 이후에 붙인다. 이 파일은 조립만 담당한다.

using YsFourcut.Host.Api;
using YsFourcut.Host.Jobs;
using YsFourcut.Host.Platform;
using YsFourcut.Host.Artifacts;
using YsFourcut.Host.Printing;
using YsFourcut.Host.Printing.Serial;
using YsFourcut.Host.Printing.Virtual;
using YsFourcut.Host.Profiles;
using YsFourcut.Host.Rendering;
using YsFourcut.Host.Security;
using YsFourcut.Host.Ops;
using YsFourcut.Host.Remote;
using YsFourcut.Host.Stylize;
using YsFourcut.Host.Worker;

const string ListenUrl = "http://127.0.0.1:4317";
const string DevScreenOrigin = "http://127.0.0.1:5173";
const string HostOrigin = "http://127.0.0.1:4317";

// 렌더 worker로 실행된 경우에는 웹 호스트를 만들지 않는다.
if (RenderWorkerEntryPoint.IsWorkerInvocation(args))
{
    return await RenderWorkerEntryPoint.RunAsync(args);
}

var builder = WebApplication.CreateBuilder(args);

builder.WebHost.UseUrls(ListenUrl);

var serviceLimits = ServiceLimits.Default;
builder.WebHost.ConfigureKestrel(kestrel =>
{
    kestrel.Limits.MaxRequestBodySize = serviceLimits.MaxRequestBodyBytes;
});

// 출력 모드는 서버 설정에서만 정한다.
var printerMode = PrinterModeResolver.Resolve(builder.Configuration["PrinterMode"]);

var localAccess = new LocalAccessOptions
{
    AllowedOrigins = builder.Environment.IsDevelopment()
        ? [DevScreenOrigin, HostOrigin]
        : [HostOrigin],
    AppUrl = builder.Environment.IsDevelopment() ? DevScreenOrigin + "/" : "/",
    MaxRequestBodyBytes = serviceLimits.MaxRequestBodyBytes,
};

builder.Services.AddSingleton(localAccess);
builder.Services.AddSingleton(serviceLimits);
builder.Services.AddSingleton(TimeProvider.System);
builder.Services.AddSingleton(new HostInfo(printerMode));
builder.Services.AddSingleton(sp => new SessionStore(sp.GetRequiredService<TimeProvider>()));
builder.Services.AddSingleton(sp => new BootstrapCodeStore(sp.GetRequiredService<TimeProvider>()));
builder.Services.AddSingleton<SessionEndpointFilter>();

// 렌더링(03번) + 종이 외관(04번). 작업 큐·HTTP 연결은 05번에서 붙인다.
builder.Services.AddSingleton(RenderLimits.Default);
builder.Services.AddSingleton<IReceiptImageBackend, CrossEscPosSkiaAdapter>();
builder.Services.AddSingleton<IReceiptAppearanceRenderer, ReceiptAppearanceRenderer>();
builder.Services.AddSingleton<ReceiptPaperComposer>();
builder.Services.AddSingleton<ReceiptRenderer>();

// 출력 작업(05번). 서버 시작 모드에 따라 백엔드 하나만 등록한다. 실행 중 서로 대체하지 않는다.
builder.Services.AddSingleton(new VirtualPrinterOptions());
builder.Services.AddSingleton<VirtualFaultStore>();
builder.Services.AddSingleton(ArtifactCacheLimits.Default);
builder.Services.AddSingleton<VirtualReceiptPrinter>();
if (printerMode == PrinterMode.Physical)
{
    // 91번: USB Virtual COM 직접 ESC/POS. 포트는 서버 설정에서만 정한다
    // (Windows·WSL: COM6, Linux: /dev/ttyACM0).
    var portName = builder.Configuration["PrinterPort"];
    if (string.IsNullOrWhiteSpace(portName))
    {
        throw new PrinterModeUnsupportedException("physical 모드에는 PrinterPort 설정(예: COM6)이 필요합니다.");
    }

    builder.Services.AddSingleton(new SerialPrinterOptions(portName.Trim()));
    builder.Services.AddSingleton<Func<SerialPrinterOptions, Stream>>(SerialPrinterOptions.OpenPort);
    builder.Services.AddSingleton<SerialEscPosPrinter>();
    // 관리자 화면의 가짜 프린터 스위치. 켜면 종이 대신 서버 외관 PNG만 만든다.
    builder.Services.AddSingleton(sp => new FakePrinterSwitch(
        available: true,
        Path.Combine(AppDirectories.ResolveConfigDirectory(sp.GetRequiredService<IConfiguration>()), "printer.json")));
    builder.Services.AddSingleton<IPrinterBackend, SwitchingPrinterBackend>();
}
else
{
    builder.Services.AddSingleton(new FakePrinterSwitch(available: false));
    builder.Services.AddSingleton<IPrinterBackend>(sp => sp.GetRequiredService<VirtualReceiptPrinter>());
}
builder.Services.AddSingleton<InMemoryReceiptArtifactStore>();
builder.Services.AddSingleton<PrinterFeed>();
builder.Services.AddSingleton(sp => new PrintJobRecordStore(
    AppDirectories.ResolveStateDirectory(sp.GetRequiredService<IConfiguration>()),
    sp.GetRequiredService<ILogger<PrintJobRecordStore>>()));
builder.Services.AddSingleton<PrintJobManager>();
builder.Services.AddHostedService<JobMaintenanceService>();
builder.Services.AddSingleton(sp =>
{
    var configuration = sp.GetRequiredService<IConfiguration>();
    var environment = sp.GetRequiredService<IHostEnvironment>();

    var presetDirectory = Path.Combine(AppContext.BaseDirectory, "Profiles");
    if (!Directory.Exists(presetDirectory))
    {
        presetDirectory = Path.Combine(environment.ContentRootPath, "Profiles");
    }

    return new PrinterProfileStore(
        // 모드에 맞는 종류의 프리셋만 고른다(virtual↔hardware 혼용 방지).
        [.. PrinterProfileStore.LoadPresets(presetDirectory).Where(p => p.Kind ==
            (printerMode == PrinterMode.Physical ? ProfileKinds.Hardware : ProfileKinds.Virtual))],
        AppDirectories.ResolveConfigDirectory(configuration),
        sp.GetRequiredService<ILogger<PrinterProfileStore>>());
});

// 93번: AI 그림체 변환. 관리자가 켜야 동작하고, 키는 환경변수 OPENAI_API_KEY에서만 읽는다.
builder.Services.AddSingleton(sp => new StylizeService(
    AppDirectories.ResolveConfigDirectory(sp.GetRequiredService<IConfiguration>()),
    string.Equals(builder.Configuration["StylizeProvider"], "fake", StringComparison.OrdinalIgnoreCase),
    new HttpClient { Timeout = TimeSpan.FromSeconds(180) },
    sp.GetRequiredService<ILogger<StylizeService>>(),
    sp.GetRequiredService<YsFourcut.Host.Ops.OpsLog>()));

// 사진 저장 QR: Cloudflare R2(키는 환경변수 R2_*에서만).
builder.Services.AddSingleton(sp => new YsFourcut.Host.Share.R2Share(
    new HttpClient { Timeout = TimeSpan.FromSeconds(30) },
    sp.GetRequiredService<YsFourcut.Host.Ops.OpsLog>()));

// 95번: 운영 로그(메모리 1000건 + state/ops-log.jsonl). 사진·키는 넣지 않는다.
builder.Services.AddSingleton(sp => new YsFourcut.Host.Ops.OpsLog(
    AppDirectories.ResolveStateDirectory(sp.GetRequiredService<IConfiguration>()),
    sp.GetRequiredService<TimeProvider>()));

builder.Services.AddSingleton(sp => new ImageArchive(
    AppDirectories.ResolveStateDirectory(sp.GetRequiredService<IConfiguration>()),
    sp.GetRequiredService<TimeProvider>(),
    sp.GetRequiredService<OpsLog>()));

builder.Services.AddSingleton<FlowStore>();

// 94번: 리모컨 명령·부스 상태(메모리).
builder.Services.AddSingleton<RemoteHub>();

var app = builder.Build();

app.UseMiddleware<ErrorHandlingMiddleware>();
app.UseMiddleware<LocalAccessMiddleware>(localAccess);

// 개발 환경은 Vite(5173)가 화면을 서빙한다. 배포판(13번)에서는 이 호스트가
// wwwroot의 웹 빌드 결과를 직접 서빙해 별도 Node 없이도 화면이 뜨게 한다.
if (!app.Environment.IsDevelopment())
{
    app.UseDefaultFiles();
    app.UseStaticFiles(new StaticFileOptions
    {
        // index.html은 매번 다시 확인한다. 다시 빌드하면 해시 붙은 자산 이름이 바뀌는데, 예전 index.html이
        // 캐시에 남으면 지워진 사진 처리 Worker를 찾다가 실패한다. 해시 붙은 자산은 그대로 캐시해도 된다.
        OnPrepareResponse = context =>
        {
            if (context.File.Name.Equals("index.html", StringComparison.OrdinalIgnoreCase))
            {
                context.Context.Response.Headers.CacheControl = "no-cache";
            }
        },
    });
}

app.MapHealthEndpoints();
app.MapBootstrapEndpoints();
app.MapPrinterEndpoints();
app.MapPrintJobEndpoints();
app.MapStylizeEndpoints();
app.MapRemoteEndpoints();
YsFourcut.Host.Share.ShareEndpoints.MapShareEndpoints(app);
app.MapOpsEndpoints();

app.Logger.LogInformation(
    "printerMode={PrinterMode}, 프로필 설정 파일={SettingsPath}",
    printerMode.ToApiValue(),
    app.Services.GetRequiredService<PrinterProfileStore>().SettingsPath);

app.Run();
return 0;

/// <summary>통합 테스트가 이 호스트를 그대로 띄우기 위해 필요한 진입점 노출.</summary>
public partial class Program;

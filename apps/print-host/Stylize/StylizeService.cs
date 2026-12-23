using System.Diagnostics;
using System.Net.Http.Headers;
using System.Text.Json;

namespace YsFourcut.Host.Stylize;

/// <summary>AI 그림체 프리셋. 기존 작품·캐릭터 이름을 쓰지 않고 유행하는 그림체를 말로만 묘사한다.</summary>
public sealed record StylePreset(string Id, string Name, string Summary, string DefaultPrompt);

/// <summary>관리자가 바꾸는 값. 설정 폴더의 stylize.json에 저장한다. API 키는 여기 두지 않는다.</summary>
public sealed record StylizeSettings(
    bool Enabled,
    string Model,
    string Quality,
    string? BasePrompt,
    IReadOnlyDictionary<string, string>? StylePrompts);

/// <summary>관리자 화면용 최근 변환 기록. 사진·결과 이미지는 넣지 않는다.</summary>
public sealed record StylizeEvent(DateTimeOffset At, string StyleId, bool Ok, long ElapsedMs, string? Error, long? Tokens = null);

/// <summary>실제 OpenAI 호출 누적(가짜 모델 제외). 숫자만 `stylize-usage.json`에 남긴다. 토큰은 응답의 usage 값 그대로.</summary>
public sealed record StylizeUsage(
    long Calls, long Succeeded, long Failed, long InputTokens, long OutputTokens, DateTimeOffset Since)
{
    public static StylizeUsage Empty() => new(0, 0, 0, 0, 0, DateTimeOffset.UtcNow);
}

public sealed class StylizeException(int statusCode, string code, string message) : Exception(message)
{
    public int StatusCode { get; } = statusCode;
    public string Code { get; } = code;
}

/// <summary>
/// 사진 한 장을 OpenAI 이미지 편집 API로 보내 흑백 일러스트로 바꾼다.
/// 관리자가 켰을 때만 동작한다. 사진과 결과는 메모리에서만 다루고 로그·파일에 남기지 않는다.
/// 키는 환경변수 OPENAI_API_KEY에서만 읽는다(설정 파일·응답·로그에 넣지 않는다).
/// </summary>
public sealed partial class StylizeService
{
    public const string DefaultModel = "gpt-image-2.6-sunburst";
    public static readonly string[] Qualities = ["low", "medium", "high"];

    public const string DefaultBasePrompt =
        "Edit the attached photo, keeping its exact composition, camera perspective and crop. " +
        "Redraw it as ONE finished landscape 4:3 illustration for a narrow thermal receipt printer: " +
        "pure black ink on white paper, very readable when downsampled to 384 pixels wide; strong simple contours, " +
        "clean white negative space, sparse intentional black fills, no gray gradients, no dense screentone, " +
        "no texture, no text, no captions, no borders, no frames. " +
        "Keep every person in the photo: the same number of people in the same positions, poses, gestures and relative sizes, " +
        "each recognizable by their own hairstyle, glasses, clothing, accessories and silhouette. " +
        "Black hair shapes must stay distinct. Do not add people, objects, logos or decorations. " +
        "Simplify the background to a few thin black lines so it never competes with the people. " +
        "Do not imitate or depict any existing copyrighted character. Style: ";

    public static readonly IReadOnlyList<StylePreset> Presets =
    [
        new("mascot", "말랑 마스코트", "작고 동그란 귀요미 캐릭터",
            "contemporary Japanese kawaii tiny round original human-derived mascot characters, pillowy circular heads " +
            "and small soft bodies, round black-dot eyes, tiny restrained mouths, simple round glasses, bold slightly " +
            "uneven sticker outlines, comically deadpan expressions. Minimal and adorable."),
        new("shoujo", "90s 순정만화", "큰 눈과 흩날리는 머리칼",
            "1990s shoujo manga ink line art, slender figures, large expressive eyes with simple white highlights, " +
            "flowing strand-like hair drawn with crisp G-pen lines, elegant clean faces, a few sparkle accents. " +
            "Line art only, no tones."),
        new("webtoon", "웹툰 SD", "2.5등신 꼬마 캐릭터",
            "Korean webtoon super-deformed chibi style, about 2.5-head proportions, big heads, small bodies, bold clean " +
            "uniform outlines, simple bright expressive faces, playful exaggerated poses kept close to the original."),
        new("pixel", "1비트 픽셀", "레트로 게임 도트",
            "1-bit retro video game pixel art, chunky clearly visible square pixels, about 128 pixels wide overall, " +
            "pure black pixels on white, crisp stair-stepped outlines, tiny pixel faces, no anti-aliasing, no dithering."),
        new("doodle", "낙서 스티커", "한 붓 그리기 같은 낙서",
            "minimalist hand-drawn doodle sticker style, one consistent thick marker line weight, very few lines, " +
            "simple potato-shaped heads, dot eyes, casual wobbly lines, lots of white space, charming and naive."),
    ];

    private const int MaxEvents = 40;
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web) { WriteIndented = true };

    private readonly string _settingsPath;
    private readonly string _usagePath;
    private StylizeUsage _usage;
    private readonly bool _fake;
    private readonly HttpClient _http;
    private readonly ILogger<StylizeService> _logger;
    private readonly SemaphoreSlim _concurrency = new(4);
    private readonly object _gate = new();
    private readonly LinkedList<StylizeEvent> _events = new();
    private StylizeSettings _settings;

    private readonly Ops.OpsLog? _ops;

    public StylizeService(string configDirectory, bool fake, HttpClient http, ILogger<StylizeService> logger, Ops.OpsLog? ops = null)
    {
        _ops = ops;
        _settingsPath = Path.Combine(configDirectory, "stylize.json");
        _fake = fake;
        _http = http;
        _logger = logger;
        _settings = Load(_settingsPath, logger);
        _usagePath = Path.Combine(configDirectory, "stylize-usage.json");
        _usage = ReadJson(_usagePath, logger) ?? StylizeUsage.Empty();
    }

    /// <summary>fake: 외부 호출 없이 입력을 그대로 돌려준다(배선 시험용, 설정 StylizeProvider=fake).</summary>
    public string Provider => _fake ? "fake" : "openai";

    public bool KeyPresent => _fake || !string.IsNullOrWhiteSpace(ApiKey);

    public StylizeSettings Settings { get { lock (_gate) return _settings; } }

    public IReadOnlyList<StylizeEvent> Events { get { lock (_gate) return [.. _events]; } }

    public StylizeUsage Usage { get { lock (_gate) return _usage; } }

    public void ResetUsage()
    {
        lock (_gate)
        {
            _usage = StylizeUsage.Empty();
            WriteJson(_usagePath, _usage);
            _ops?.Info("admin", "AI 사용량 초기화");
        }
    }

    public string BasePrompt => Settings.BasePrompt ?? DefaultBasePrompt;

    public string StylePrompt(StylePreset preset)
        => Settings.StylePrompts is { } map && map.TryGetValue(preset.Id, out var custom) ? custom : preset.DefaultPrompt;

    public void Save(StylizeSettings settings)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(_settingsPath)!);
        var temp = _settingsPath + ".tmp";
        WriteJson(_settingsPath, settings);
        lock (_gate) _settings = settings;
        _ops?.Info("admin", $"AI 설정 저장: {(settings.Enabled ? "켜짐" : "꺼짐")} · {settings.Model} · {settings.Quality}");
    }

    public async Task<(byte[] Image, string MimeType)> StylizeAsync(byte[] photo, string styleId, CancellationToken ct)
    {
        var settings = Settings;
        var preset = Presets.FirstOrDefault(p => p.Id == styleId)
            ?? throw new StylizeException(400, "VALIDATION_FAILED", "알 수 없는 그림체입니다.");
        if (!settings.Enabled)
        {
            throw new StylizeException(409, "STYLIZE_DISABLED", "AI 그림체 변환이 꺼져 있어요. 관리자 화면에서 켜 주세요.");
        }

        if (!KeyPresent)
        {
            throw new StylizeException(503, "STYLIZE_NOT_CONFIGURED", "OpenAI API 키(OPENAI_API_KEY)가 설정되지 않았어요.");
        }

        var watch = Stopwatch.StartNew();
        await _concurrency.WaitAsync(ct);
        try
        {
            var result = _fake
                ? await FakeAsync(photo, ct)
                : await CallOpenAiAsync(photo, BasePrompt + StylePrompt(preset), settings, ct);
            Record(new StylizeEvent(DateTimeOffset.UtcNow, styleId, true, watch.ElapsedMilliseconds, null,
                _fake ? null : result.InputTokens + result.OutputTokens));
            if (!_fake) Count(ok: true, result.InputTokens, result.OutputTokens);
            return (result.Image, result.MimeType);
        }
        catch (Exception ex) when (ex is not OperationCanceledException || !ct.IsCancellationRequested)
        {
            var failure = ex as StylizeException
                ?? new StylizeException(502, "STYLIZE_FAILED", "그림 변환 서버에 연결하지 못했어요.");
            Record(new StylizeEvent(DateTimeOffset.UtcNow, styleId, false, watch.ElapsedMilliseconds, failure.Message));
            if (!_fake) Count(ok: false, 0, 0);
            _logger.LogWarning("그림체 변환 실패 style={Style} code={Code} ({Type})", styleId, failure.Code, ex.GetType().Name);
            throw failure;
        }
        finally
        {
            _concurrency.Release();
        }
    }

    private static string? ApiKey => Environment.GetEnvironmentVariable("OPENAI_API_KEY");

    private static async Task<(byte[] Image, string MimeType, long InputTokens, long OutputTokens)> FakeAsync(byte[] photo, CancellationToken ct)
    {
        await Task.Delay(1200, ct);
        return (photo, "image/jpeg", 0, 0);
    }

    private async Task<(byte[] Image, string MimeType, long InputTokens, long OutputTokens)> CallOpenAiAsync(byte[] photo, string prompt, StylizeSettings settings, CancellationToken ct)
    {
        using var form = new MultipartFormDataContent();
        var image = new ByteArrayContent(photo);
        image.Headers.ContentType = new MediaTypeHeaderValue("image/jpeg");
        form.Add(image, "image[]", "photo.jpg");
        form.Add(new StringContent(settings.Model), "model");
        form.Add(new StringContent(prompt), "prompt");
        // 컷 비율(4:3) 그대로. 16의 배수이고 최소 화소 수 이상이다.
        form.Add(new StringContent("1024x768"), "size");
        form.Add(new StringContent(settings.Quality), "quality");
        form.Add(new StringContent("jpeg"), "output_format");
        form.Add(new StringContent("85"), "output_compression");

        using var request = new HttpRequestMessage(HttpMethod.Post, "https://api.openai.com/v1/images/edits") { Content = form };
        request.Headers.Authorization = new AuthenticationHeaderValue("Bearer", ApiKey);
        using var response = await _http.SendAsync(request, ct);
        var body = await response.Content.ReadAsStringAsync(ct);
        if (!response.IsSuccessStatusCode)
        {
            // 오류 본문에는 사진·키가 없다. 운영자가 원인을 알 수 있게 message만 옮긴다.
            string? upstream = null;
            try { upstream = JsonDocument.Parse(body).RootElement.GetProperty("error").GetProperty("message").GetString(); }
            catch (Exception) { }
            throw new StylizeException(502, "STYLIZE_FAILED", $"OpenAI 오류 {(int)response.StatusCode}: {DescribeUpstream(response.StatusCode, upstream)}");
        }

        var root = JsonDocument.Parse(body).RootElement;
        var b64 = root.GetProperty("data")[0].GetProperty("b64_json").GetString()
            ?? throw new StylizeException(502, "STYLIZE_FAILED", "OpenAI 응답에 이미지가 없어요.");
        long Tokens(string name) => root.TryGetProperty("usage", out var usage)
            && usage.TryGetProperty(name, out var value) && value.TryGetInt64(out var n) ? n : 0;
        return (Convert.FromBase64String(b64), "image/jpeg", Tokens("input_tokens"), Tokens("output_tokens"));
    }

    private void Count(bool ok, long input, long output)
    {
        lock (_gate)
        {
            var u = _usage;
            _usage = u with
            {
                Calls = u.Calls + 1,
                Succeeded = u.Succeeded + (ok ? 1 : 0),
                Failed = u.Failed + (ok ? 0 : 1),
                InputTokens = u.InputTokens + input,
                OutputTokens = u.OutputTokens + output,
            };
            try { WriteJson(_usagePath, _usage); }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                // 사용량 파일 문제로 이미 비용이 든 변환 결과를 버리지 않는다.
                _logger.LogWarning("사용량 파일을 쓰지 못했습니다: {Type}", ex.GetType().Name);
            }
        }
    }

    /// <summary>
    /// OpenAI 오류 문구를 운영 로그·화면용으로. 키 오류(401/403) 문구에는 가린 키 일부가 들어 있으므로 옮기지 않고,
    /// 그 밖의 문구에서도 sk-로 시작하는 조각은 지운다. 자주 나는 상황은 할 일을 덧붙인다.
    /// </summary>
    public static string DescribeUpstream(System.Net.HttpStatusCode status, string? upstream) => (int)status switch
    {
        401 or 403 => "API 키가 틀렸거나 권한이 없어요. ~/.config/YSFourcut/openai.env의 키를 확인하세요.",
        429 => "요청이 너무 많거나 크레딧이 부족해요. 잠시 뒤 다시 하거나 OpenAI 결제·한도를 확인하세요.",
        _ when upstream is null => "응답을 해석하지 못했어요.",
        400 when upstream.Contains("safety", StringComparison.OrdinalIgnoreCase) || upstream.Contains("moderation", StringComparison.OrdinalIgnoreCase)
            => "이 사진은 안전 정책으로 변환이 거절됐어요. 원본 사진으로 출력하세요.",
        _ => SecretPattern().Replace(upstream, "sk-…"),
    };

    [System.Text.RegularExpressions.GeneratedRegex(@"sk-[A-Za-z0-9*_\-]+")]
    private static partial System.Text.RegularExpressions.Regex SecretPattern();

    private static void WriteJson<T>(string path, T value)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(path)!);
        var temp = path + ".tmp";
        File.WriteAllText(temp, JsonSerializer.Serialize(value, JsonOptions));
        File.Move(temp, path, overwrite: true);
    }

    private static StylizeUsage? ReadJson(string path, ILogger logger)
    {
        try
        {
            return File.Exists(path) ? JsonSerializer.Deserialize<StylizeUsage>(File.ReadAllText(path), JsonOptions) : null;
        }
        catch (Exception ex)
        {
            logger.LogWarning("stylize-usage.json을 읽지 못해 0부터 셉니다: {Type}", ex.GetType().Name);
            return null;
        }
    }

    private void Record(StylizeEvent e)
    {
        _ops?.Add(e.Ok ? Ops.OpsLevels.Info : Ops.OpsLevels.Warn, "stylize",
            $"{e.StyleId} {(e.Ok ? "성공" : "실패")} {e.ElapsedMs / 1000.0:0.0}초"
            + (e.Tokens is { } t ? $" · {t:N0} 토큰" : "") + (_fake ? " (가짜 모델)" : ""),
            null, null, e.Error);
        lock (_gate)
        {
            _events.AddFirst(e);
            while (_events.Count > MaxEvents) _events.RemoveLast();
        }
    }

    private static StylizeSettings Load(string path, ILogger logger)
    {
        var fallback = new StylizeSettings(false, DefaultModel, "medium", null, null);
        try
        {
            return File.Exists(path)
                ? JsonSerializer.Deserialize<StylizeSettings>(File.ReadAllText(path), JsonOptions) ?? fallback
                : fallback;
        }
        catch (Exception ex)
        {
            logger.LogWarning("stylize.json을 읽지 못해 기본값(꺼짐)을 씁니다: {Type}", ex.GetType().Name);
            return fallback;
        }
    }
}

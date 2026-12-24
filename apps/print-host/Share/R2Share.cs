using System.Security.Cryptography;
using System.Text;
using YsFourcut.Host.Contracts;
using YsFourcut.Host.Ops;
using YsFourcut.Host.Security;

namespace YsFourcut.Host.Share;

/// <summary>
/// 사진 저장 → Cloudflare R2에 올리고 24시간짜리 다운로드 링크(QR)를 준다. 사용자가 결과 화면에서 누를 때만.
/// 키는 환경변수(R2_ACCOUNT_ID·R2_ACCESS_KEY_ID·R2_SECRET_ACCESS_KEY·R2_BUCKET)에서만 읽고 로그·응답에 넣지 않는다.
/// 파일 삭제는 버킷의 수명 규칙(1일)에 맡긴다. 링크는 서명이 24시간 뒤 만료된다.
/// </summary>
public sealed class R2Share(HttpClient http, OpsLog? ops = null)
{
    public static readonly TimeSpan LinkLifetime = TimeSpan.FromHours(24);

    static string? Env(string name) => Environment.GetEnvironmentVariable(name) is { Length: > 0 } v ? v : null;

    public bool Configured => Env("R2_ACCOUNT_ID") is not null && Env("R2_ACCESS_KEY_ID") is not null
        && Env("R2_SECRET_ACCESS_KEY") is not null && Env("R2_BUCKET") is not null;

    public async Task<(string Url, DateTimeOffset ExpiresAt)> UploadAsync(byte[] data, string contentType, string kind, CancellationToken ct)
    {
        var now = DateTimeOffset.UtcNow;
        var ext = contentType == "image/png" ? "png" : "jpg";
        var key = $"share/{now:yyyyMMdd}/{Guid.NewGuid():N}-{kind}.{ext}";
        var host = $"{Env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com";
        var path = $"/{Env("R2_BUCKET")}/{key}";
        var put = SigV4.Presign("PUT", host, path, "auto", Env("R2_ACCESS_KEY_ID")!, Env("R2_SECRET_ACCESS_KEY")!, now, TimeSpan.FromMinutes(5));
        using var body = new ByteArrayContent(data);
        body.Headers.ContentType = new(contentType);
        using var response = await http.PutAsync(put, body, ct);
        if (!response.IsSuccessStatusCode)
        {
            // 응답 본문에는 키가 없지만 길이만 줄여 남긴다.
            var text = await response.Content.ReadAsStringAsync(ct);
            ops?.Warn("share", $"R2 업로드 실패 {(int)response.StatusCode}", detail: text.Length > 200 ? text[..200] : text);
            throw new HttpRequestException($"R2 업로드 실패 ({(int)response.StatusCode})");
        }

        var get = SigV4.Presign("GET", host, path, "auto", Env("R2_ACCESS_KEY_ID")!, Env("R2_SECRET_ACCESS_KEY")!, now, LinkLifetime);
        ops?.Info("share", $"사진 링크 만듦 ({kind}, {data.Length / 1024}KB)");
        return (get, now + LinkLifetime);
    }
}

/// <summary>AWS SigV4 쿼리 서명(S3 호환 presigned URL). R2는 region "auto", service "s3".</summary>
public static class SigV4
{
    public static string Presign(string method, string host, string path, string region, string accessKey, string secretKey,
        DateTimeOffset now, TimeSpan expires)
    {
        var date = now.UtcDateTime.ToString("yyyyMMdd");
        var amzDate = now.UtcDateTime.ToString("yyyyMMdd'T'HHmmss'Z'");
        var scope = $"{date}/{region}/s3/aws4_request";
        var query = new SortedDictionary<string, string>(StringComparer.Ordinal)
        {
            ["X-Amz-Algorithm"] = "AWS4-HMAC-SHA256",
            ["X-Amz-Credential"] = $"{accessKey}/{scope}",
            ["X-Amz-Date"] = amzDate,
            ["X-Amz-Expires"] = ((int)expires.TotalSeconds).ToString(),
            ["X-Amz-SignedHeaders"] = "host",
        };
        var canonicalQuery = string.Join('&', query.Select(kv => $"{Uri.EscapeDataString(kv.Key)}={Uri.EscapeDataString(kv.Value)}"));
        var canonicalPath = string.Join('/', path.Split('/').Select(Uri.EscapeDataString));
        var canonical = $"{method}\n{canonicalPath}\n{canonicalQuery}\nhost:{host}\n\nhost\nUNSIGNED-PAYLOAD";
        var toSign = $"AWS4-HMAC-SHA256\n{amzDate}\n{scope}\n{Hex(SHA256.HashData(Encoding.UTF8.GetBytes(canonical)))}";
        var key = Hmac(Hmac(Hmac(Hmac(Encoding.UTF8.GetBytes("AWS4" + secretKey), date), region), "s3"), "aws4_request");
        var signature = Hex(Hmac(key, toSign));
        return $"https://{host}{canonicalPath}?{canonicalQuery}&X-Amz-Signature={signature}";
    }

    static byte[] Hmac(byte[] key, string data) => HMACSHA256.HashData(key, Encoding.UTF8.GetBytes(data));
    static string Hex(byte[] bytes) => Convert.ToHexStringLower(bytes);
}

public sealed record ShareRequest(int SchemaVersion, string? Kind, string? ContentType, string? DataBase64);
public sealed record ShareResponse(string Url, DateTimeOffset ExpiresAt);

public static class ShareEndpoints
{
    public static void MapShareEndpoints(this WebApplication app)
    {
        app.MapGet("/api/share", (R2Share share) => Results.Ok(new { schemaVersion = ApiSchema.Version, ready = share.Configured }))
            .RequireLocalSession();

        app.MapPost("/api/share", async (ShareRequest? request, R2Share share, CancellationToken ct) =>
        {
            if (request is null || request.SchemaVersion != ApiSchema.Version)
            {
                return ApiResults.Error(400, ErrorCodes.SchemaVersionUnsupported, $"지원하는 schemaVersion은 {ApiSchema.Version}입니다.");
            }
            if (request.Kind is not ("art" or "photo") || request.ContentType is not ("image/png" or "image/jpeg"))
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "kind는 art/photo, contentType은 image/png·image/jpeg만 받아요.");
            }
            if (!share.Configured)
            {
                return ApiResults.Error(503, "SHARE_NOT_CONFIGURED", "사진 저장소(R2) 키가 설정되지 않았어요.");
            }

            byte[] data;
            try
            {
                data = Convert.FromBase64String(request.DataBase64 ?? string.Empty);
            }
            catch (FormatException)
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "이미지 데이터가 올바르지 않아요.");
            }
            if (data.Length == 0)
            {
                return ApiResults.Error(400, ErrorCodes.ValidationFailed, "이미지가 비어 있어요.");
            }

            try
            {
                var (url, expiresAt) = await share.UploadAsync(data, request.ContentType, request.Kind, ct);
                return Results.Ok(new ShareResponse(url, expiresAt));
            }
            catch (Exception e) when (e is HttpRequestException or TaskCanceledException)
            {
                return ApiResults.Error(502, "SHARE_UPLOAD_FAILED", "사진을 올리지 못했어요. 인터넷 연결을 확인해 주세요.");
            }
        }).RequireLocalSession();
    }
}

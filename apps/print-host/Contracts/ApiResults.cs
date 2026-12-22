namespace YsFourcut.Host.Contracts;

/// <summary>구조화된 오류 응답을 만드는 단일 지점.</summary>
public static class ApiResults
{
    public static IResult Error(
        int statusCode,
        string code,
        string message,
        IReadOnlyDictionary<string, object?>? details = null)
        => new LoggedError(statusCode, new ApiErrorDetail(code, message, details));

    public static IResult Error(int statusCode, ApiErrorDetail detail) => new LoggedError(statusCode, detail);

    /// <summary>95번: 모든 오류 응답을 운영 로그에도 남긴다(경로·코드·문구만, 본문·사진 없음).</summary>
    private sealed class LoggedError(int statusCode, ApiErrorDetail detail) : IResult
    {
        public Task ExecuteAsync(HttpContext httpContext)
        {
            Log(httpContext, statusCode, detail.Code, detail.Message);
            return Results.Json(new ApiErrorBody(ApiSchema.Version, detail), statusCode: statusCode).ExecuteAsync(httpContext);
        }
    }

    // 끊긴 탭이 몇 초마다 같은 401을 받아도 로그를 덮지 않게, 같은 경로·코드는 30초에 한 번만 적는다.
    private static readonly System.Collections.Concurrent.ConcurrentDictionary<string, long> LastLogged = new();

    private static void Log(HttpContext context, int statusCode, string code, string message)
    {
        var key = $"{context.Request.Method} {context.Request.Path} {code}";
        var now = Environment.TickCount64;
        if (LastLogged.TryGetValue(key, out var last) && now - last < 30_000) return;
        LastLogged[key] = now;
        if (LastLogged.Count > 500) LastLogged.Clear();
        var ops = context.RequestServices.GetService<Ops.OpsLog>();
        ops?.Add(statusCode >= 500 ? Ops.OpsLevels.Error : Ops.OpsLevels.Warn, "api",
            $"{context.Request.Method} {context.Request.Path} → {statusCode} {code}: {message}",
            null, null, null);
    }

    /// <summary>아직 구현하지 않은 경계. 가짜 성공을 반환하지 않는다.</summary>
    public static IResult NotImplemented(string what, string implementedIn)
        => Error(
            StatusCodes.Status501NotImplemented,
            ErrorCodes.NotImplemented,
            $"{what}은(는) 아직 구현하지 않았습니다.",
            new Dictionary<string, object?>
            {
                ["implementedIn"] = implementedIn,
            });

    public static async Task WriteErrorAsync(
        HttpContext context,
        int statusCode,
        string code,
        string message,
        IReadOnlyDictionary<string, object?>? details = null)
    {
        Log(context, statusCode, code, message);
        context.Response.StatusCode = statusCode;
        context.Response.ContentType = "application/json; charset=utf-8";
        await context.Response.WriteAsJsonAsync(
            new ApiErrorBody(ApiSchema.Version, new ApiErrorDetail(code, message, details)));
    }
}

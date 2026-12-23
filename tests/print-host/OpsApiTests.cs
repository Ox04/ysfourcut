using System.Net;
using System.Text.Json;
using YsFourcut.Host.Tests.Support;

namespace YsFourcut.Host.Tests;

/// <summary>95번: 관리자 작업 상세·운영 로그·관리자 다시 출력(새 작업 번호, 자동 아님).</summary>
public sealed class OpsApiTests
{
    [Fact]
    public async Task Admin_sees_job_history_logs_and_can_reprint_as_a_new_job()
    {
        using var factory = new PrintHostFactory();
        using var client = factory.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(client);

        var revision = (await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/printer-profile")))
            .GetProperty("profile").GetProperty("revision").GetString();
        var jobId = Guid.NewGuid().ToString();
        var stride = 576 / 8;
        var post = await client.PostAsync("/api/print-jobs", PrintHostFactory.JsonBody(new
        {
            schemaVersion = 1,
            clientJobId = jobId,
            profileId = "virtual-80mm-8dpmm",
            profileRevision = revision,
            bitmap = new { widthDots = 576, heightDots = 64, strideBytes = stride, bitOrder = "msb-first", blackBit = 1,
                dataBase64 = Convert.ToBase64String(new byte[stride * 64]) },
        }));
        Assert.Equal(HttpStatusCode.Accepted, post.StatusCode);

        var job = await WaitForAsync(client, jobId, "rendered");
        Assert.True(job.GetProperty("canReprint").GetBoolean());
        Assert.Equal(3, job.GetProperty("artifacts").GetArrayLength());
        var states = job.GetProperty("history").EnumerateArray().Select(h => h.GetProperty("state").GetString()).ToList();
        Assert.Equal("accepted", states[0]);
        Assert.Equal("rendered", states[^1]);

        var png = await client.GetAsync($"/api/admin/jobs/{jobId}/artifacts/appearance");
        Assert.Equal("image/png", png.Content.Headers.ContentType?.MediaType);

        // 손님이 '처음으로'를 눌러 서버 이미지가 지워져도, 보관 시간 안에는 관리자가 다시 그릴 수 있다.
        await client.PostAsync("/api/session/artifacts/clear", PrintHostFactory.JsonBody(new { schemaVersion = 1 }));
        var gone = await client.GetAsync($"/api/admin/jobs/{jobId}/artifacts/appearance");
        Assert.Equal(HttpStatusCode.Gone, gone.StatusCode);

        var reprint = await PrintHostFactory.ReadJsonAsync(await client.PostAsync(
            $"/api/admin/jobs/{jobId}/reprint", PrintHostFactory.JsonBody(new { schemaVersion = 1, target = "current" })));
        var newId = reprint.GetProperty("clientJobId").GetString()!;
        Assert.NotEqual(jobId, newId);
        Assert.Equal(jobId, reprint.GetProperty("reprintOf").GetString());
        Assert.Equal("admin", reprint.GetProperty("origin").GetString());
        await WaitForAsync(client, newId, "rendered");

        // 가짜 프린터 창은 서버 알림으로 받는다: 손님 출력과 관리자 다시 출력 모두 같은 길.
        var now = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/printer/feed"));
        Assert.Equal(2, now.GetProperty("seq").GetInt64());
        Assert.Equal(0, now.GetProperty("jobs").GetArrayLength()); // after 없이 = 지금 순번만
        var feed = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/printer/feed?after=0"));
        Assert.Equal([jobId, newId], feed.GetProperty("jobs").EnumerateArray().Select(j => j.GetProperty("clientJobId").GetString()));

        var badTarget = await client.PostAsync(
            $"/api/admin/jobs/{jobId}/reprint", PrintHostFactory.JsonBody(new { schemaVersion = 1, target = "laser" }));
        Assert.Equal(HttpStatusCode.BadRequest, badTarget.StatusCode);

        var clientLog = await client.PostAsync("/api/ops/client-log", PrintHostFactory.JsonBody(
            new { schemaVersion = 1, level = "error", area = "camera", message = "카메라가 꺼졌어요" }));
        Assert.Equal(HttpStatusCode.NoContent, clientLog.StatusCode);

        var logs = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/logs?limit=200"));
        var lines = logs.GetProperty("entries").EnumerateArray()
            .Select(e => $"{e.GetProperty("area").GetString()}|{e.GetProperty("message").GetString()}").ToList();
        Assert.Contains(lines, l => l.StartsWith("web:camera|카메라가 꺼졌어요"));
        Assert.Contains(lines, l => l.StartsWith("admin|관리자가 다시 출력"));
        Assert.Contains(lines, l => l.StartsWith("api|POST /api/admin/jobs/") && l.Contains("VALIDATION_FAILED"));
        Assert.Contains(lines, l => l.StartsWith("print|rendered"));

        var sessions = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/sessions"));
        Assert.True(sessions.GetArrayLength() >= 1);

        // 보관함: 원본 컷 업로드(JPEG만), 비트맵·결과 PNG 저장, 보관함 비트맵으로 다시 출력, 삭제.
        var jpeg = new byte[] { 0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3 };
        Assert.Equal(HttpStatusCode.NoContent, (await client.PostAsync("/api/ops/photo", PrintHostFactory.JsonBody(
            new { schemaVersion = 1, label = "cut-1", imageBase64 = Convert.ToBase64String(jpeg) }))).StatusCode);
        Assert.Equal(HttpStatusCode.BadRequest, (await client.PostAsync("/api/ops/photo", PrintHostFactory.JsonBody(
            new { schemaVersion = 1, label = "x", imageBase64 = Convert.ToBase64String([1, 2, 3, 4]) }))).StatusCode);

        var day = (await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/archive")))
            .GetProperty("days")[0].GetProperty("day").GetString()!;
        var names = (await PrintHostFactory.ReadJsonAsync(await client.GetAsync($"/api/admin/archive/{day}")))
            .EnumerateArray().Select(f => f.GetProperty("name").GetString()!).ToList();
        Assert.Contains(names, n => n.EndsWith("_cut-1.jpg"));
        Assert.Contains(names, n => n.EndsWith($"_bitmap-{jobId}.json"));
        Assert.Contains(names, n => n.Contains(jobId[..8]) && n.EndsWith("_appearance.png"));
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync($"/api/admin/archive/{day}/..%2Fops-log.jsonl")).StatusCode);

        var bitmapFile = names.First(n => n.EndsWith($"_bitmap-{jobId}.json"));
        var fromArchive = await PrintHostFactory.ReadJsonAsync(await client.PostAsync(
            $"/api/admin/archive/{day}/{bitmapFile}/reprint", PrintHostFactory.JsonBody(new { schemaVersion = 1, target = "virtual" })));
        await WaitForAsync(client, fromArchive.GetProperty("clientJobId").GetString()!, "rendered");

        var delete = new HttpRequestMessage(HttpMethod.Delete, "/api/admin/archive")
        {
            Content = PrintHostFactory.JsonBody(new { schemaVersion = 1 }),
        };
        Assert.True((await PrintHostFactory.ReadJsonAsync(await client.SendAsync(delete))).GetProperty("deleted").GetInt32() >= names.Count);
        Assert.Equal(0, (await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/archive"))).GetProperty("days").GetArrayLength());
    }

    [Fact]
    public void Fake_printer_switch_survives_restart_through_config_file()
    {
        var file = Path.Combine(Path.GetTempPath(), $"ysf-printer-{Guid.NewGuid():N}.json");
        try
        {
            new YsFourcut.Host.Printing.FakePrinterSwitch(true, file).On = true;
            Assert.True(new YsFourcut.Host.Printing.FakePrinterSwitch(true, file).On);
            Assert.False(new YsFourcut.Host.Printing.FakePrinterSwitch(false, file).On); // 가상 전용 호스트는 스위치 없음
            File.WriteAllText(file, "깨짐");
            Assert.False(new YsFourcut.Host.Printing.FakePrinterSwitch(true, file).On); // 깨지면 실물(꺼짐)으로
        }
        finally
        {
            File.Delete(file);
        }
    }

    [Fact]
    public async Task Flow_ties_shot_ai_compose_and_print_and_admin_can_redo_one_cut()
    {
        using var factory = new PrintHostFactory { StylizeProvider = "fake" };
        using var client = factory.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(client);
        await client.PutAsync("/api/admin/stylize", PrintHostFactory.JsonBody(new { schemaVersion = 1, enabled = true }));

        var flow = "page1234-1";
        var jpeg = Convert.ToBase64String(new byte[] { 0xFF, 0xD8, 0xFF, 0xE0, 1, 2, 3 });
        await client.PostAsync("/api/ops/photo", PrintHostFactory.JsonBody(new { schemaVersion = 1, label = "cut-1", imageBase64 = jpeg, flowId = flow, cut = 1 }));
        var ai = await client.PostAsync("/api/stylize", PrintHostFactory.JsonBody(new { schemaVersion = 1, styleId = "mascot", imageBase64 = jpeg, flowId = flow, cut = 1 }));
        Assert.Equal(HttpStatusCode.OK, ai.StatusCode);

        var jobId = Guid.NewGuid().ToString();
        Assert.Equal(HttpStatusCode.NoContent, (await client.PostAsync($"/api/flows/{flow}/report", PrintHostFactory.JsonBody(
            new { schemaVersion = 1, step = "compose", status = "ok", settings = new { frame = "classic", artStyle = "mascot" } }))).StatusCode);
        Assert.Equal(HttpStatusCode.NoContent, (await client.PostAsync($"/api/flows/{flow}/report", PrintHostFactory.JsonBody(
            new { schemaVersion = 1, step = "print", status = "info", jobId }))).StatusCode);
        Assert.Equal(HttpStatusCode.BadRequest, (await client.PostAsync($"/api/flows/{flow}/report", PrintHostFactory.JsonBody(
            new { schemaVersion = 1, step = "hack", status = "ok" }))).StatusCode);

        var redo = await client.PostAsync($"/api/admin/flows/{flow}/cuts/1/stylize", PrintHostFactory.JsonBody(new { schemaVersion = 1, styleId = "pixel" }));
        Assert.Equal(HttpStatusCode.OK, redo.StatusCode);

        var view = (await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/flows")))[0];
        var f = view.GetProperty("flow");
        var cut = f.GetProperty("cuts").GetProperty("1");
        Assert.Equal(flow, f.GetProperty("id").GetString());
        Assert.NotNull(cut.GetProperty("photo").GetProperty("name").GetString());
        Assert.Equal("ok", cut.GetProperty("aiStatus").GetString());
        Assert.Equal("pixel", cut.GetProperty("aiStyle").GetString());
        Assert.Equal(2, cut.GetProperty("aiTries").GetInt32());
        Assert.True(cut.GetProperty("aiByAdmin").GetBoolean());
        Assert.Equal("ok", f.GetProperty("composeStatus").GetString());
        Assert.Equal("mascot", f.GetProperty("composeSettings").GetProperty("artStyle").GetString());
        Assert.Equal(jobId, view.GetProperty("prints")[0].GetProperty("jobId").GetString());
    }

    private static async Task<JsonElement> WaitForAsync(HttpClient client, string jobId, string state)
    {
        for (var i = 0; i < 200; i++)
        {
            var jobs = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/jobs"));
            var job = jobs.EnumerateArray().FirstOrDefault(j => j.GetProperty("clientJobId").GetString() == jobId);
            if (job.ValueKind != JsonValueKind.Undefined && job.GetProperty("state").GetString() == state) return job;
            await Task.Delay(50);
        }

        throw new TimeoutException($"{jobId} did not reach {state}");
    }
}

using System.Net;
using System.Text;
using System.Text.Json;
using Microsoft.Extensions.Time.Testing;
using YsFourcut.Host.Jobs;
using YsFourcut.Host.Ops;
using YsFourcut.Host.Printing;
using YsFourcut.Host.Tests.Support;

namespace YsFourcut.Host.Tests;

/// <summary>96번: 운영 중 날 만한 오류 상황(파일 손상·권한·동시 요청·재시작·중복 번호·외부 API 오류).</summary>
public sealed class FailureHardeningTests : IDisposable
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), $"ysf-hard-{Guid.NewGuid():N}");
    private readonly FakeTimeProvider _clock = new(new DateTimeOffset(2026, 12, 23, 3, 0, 0, TimeSpan.Zero));

    public void Dispose()
    {
        if (Directory.Exists(_dir)) Directory.Delete(_dir, true);
    }

    private (ImageArchive Archive, FlowStore Flows) NewStore()
    {
        var ops = OpsLog.InMemory();
        var archive = new ImageArchive(_dir, _clock, ops);
        return (archive, new FlowStore(archive, _clock, ops));
    }

    [Fact]
    public void New_flow_survives_when_store_is_full_and_keeps_all_cuts_after_reload()
    {
        var (_, flows) = NewStore();
        for (var i = 0; i < 300; i++)
        {
            flows.Update($"old-flow-{i:000}", null, _ => { }, "start", OpsLevels.Info, "시작");
            _clock.Advance(TimeSpan.FromSeconds(1));
        }

        flows.Update("new-flow-301", null, f => flows.Cut(f, 1).AiStatus = "ok", "shot", OpsLevels.Info, "1컷");
        flows.Update("new-flow-301", null, f => flows.Cut(f, 2).AiStatus = "ok", "shot", OpsLevels.Info, "2컷");

        Assert.NotNull(flows.Find("new-flow-301"));
        Assert.Null(flows.Find("old-flow-000")); // 가장 오래된 것이 메모리에서 빠진다(파일은 남음)
        var reloaded = NewStore().Flows.Find("new-flow-301");
        Assert.NotNull(reloaded);
        Assert.Equal([1, 2], reloaded.Cuts.Keys.Order());
    }

    [Fact]
    public async Task Admin_reading_flows_while_booth_writes_never_throws()
    {
        var (_, flows) = NewStore();
        flows.Update("busy-flow-1", null, _ => { }, "start", OpsLevels.Info, "시작");
        // 횟수로 제한한다(시간으로 돌리면 다른 시간 민감 테스트와 CPU를 다툰다).
        var done = false;
        var writer = Task.Run(() =>
        {
            for (var i = 0; i < 400; i++)
            {
                flows.Update("busy-flow-1", null, f => flows.Cut(f, i % 4 + 1).AiTries++, "ai", OpsLevels.Info, $"{i}");
            }

            Volatile.Write(ref done, true);
        });
        var reader = Task.Run(() =>
        {
            while (!Volatile.Read(ref done)) JsonSerializer.Serialize(flows.Recent(30));
        });

        await Task.WhenAll(writer, reader);
    }

    [Fact]
    public void Flow_file_write_is_atomic_and_leaves_no_temp_file()
    {
        var (archive, flows) = NewStore();
        flows.Update("atomic-flow-1", null, _ => { }, "start", OpsLevels.Info, "시작");
        var dayDir = Directory.GetDirectories(archive.Root!).Single();
        Assert.Empty(Directory.GetFiles(dayDir, "*.tmp"));
        JsonDocument.Parse(File.ReadAllBytes(Path.Combine(dayDir, "flow-atomic-flow-1.json")));
    }

    [Fact]
    public async Task Flow_cut_never_stays_working_after_unexpected_ai_error()
    {
        var (archive, flows) = NewStore();
        // 키가 없는 실제(openai) 서비스: StylizeException이 아닌 오류도 'error'로 끝나야 한다.
        var config = Path.Combine(_dir, "config");
        Directory.CreateDirectory(config);
        File.WriteAllText(Path.Combine(config, "stylize.json"), "{\"enabled\":true}");
        var service = new Stylize.StylizeService(config, fake: false, new HttpClient(new ThrowingHandler()),
            Microsoft.Extensions.Logging.Abstractions.NullLogger<Stylize.StylizeService>.Instance);

        await Assert.ThrowsAnyAsync<Exception>(() => FlowStylize.RunAsync(
            service, archive, flows, null, "err-flow-01", 1, "mascot", [1, 2, 3], false, CancellationToken.None));

        Assert.Equal("error", flows.Find("err-flow-01")!.Cuts[1].AiStatus);
    }

    [Fact]
    public void Ops_log_keeps_entries_after_a_corrupt_line()
    {
        var state = Path.Combine(_dir, "state");
        Directory.CreateDirectory(state);
        var log = new OpsLog(state, _clock);
        log.Info("test", "하나");
        log.Info("test", "둘");
        var file = Directory.GetFiles(state, "ops-log*.jsonl").Single();
        File.AppendAllText(file, "{\"seq\":99, 반쪽 줄\n");
        var tail = new OpsLog(state, _clock);
        tail.Info("test", "셋");

        var reloaded = new OpsLog(state, _clock);
        var messages = reloaded.Query(0, null, null, null, 100).Select(e => e.Message).ToList();
        Assert.Contains("하나", messages);
        Assert.Contains("셋", messages);
        Assert.True(reloaded.LastSeq >= 3);
    }

    [Fact]
    public void Archive_rejects_truncated_bitmap_and_reads_deleted_file_as_null()
    {
        var bitmap = new DecodedBitmap(16, 2, 2, new byte[4], "digest");
        var good = JsonSerializer.SerializeToUtf8Bytes(bitmap, new JsonSerializerOptions(JsonSerializerDefaults.Web));
        Assert.NotNull(ImageArchive.ReadBitmap(good));
        Assert.Null(ImageArchive.ReadBitmap(JsonSerializer.SerializeToUtf8Bytes(bitmap with { Data = new byte[3] },
            new JsonSerializerOptions(JsonSerializerDefaults.Web))));
        Assert.Null(ImageArchive.ReadBitmap(Encoding.UTF8.GetBytes("{\"widthDots\":16")));

        var (archive, _) = NewStore();
        var saved = archive.Save(null, null, "x.png", [1])!.Value;
        File.Delete(Path.Combine(archive.Root!, saved.Day, saved.Name));
        Assert.Null(archive.Read(saved.Day, saved.Name));
    }

    [Fact]
    public void Archive_delete_reports_what_it_could_not_delete_instead_of_throwing()
    {
        if (OperatingSystem.IsWindows() || Environment.UserName == "root") return; // 권한으로 막을 수 없는 환경
        var (archive, _) = NewStore();
        var saved = archive.Save(null, null, "a.png", [1])!.Value;
        var dayDir = Path.Combine(archive.Root!, saved.Day);
        var locked = Directory.CreateDirectory(Path.Combine(dayDir, "locked"));
        File.WriteAllBytes(Path.Combine(locked.FullName, "inner"), [1]);
        File.SetUnixFileMode(locked.FullName, UnixFileMode.UserRead | UnixFileMode.UserExecute);
        try
        {
            var (deleted, failed) = archive.Delete(null, null);
            Assert.Equal(1, deleted);
            Assert.NotEmpty(failed);
        }
        finally
        {
            File.SetUnixFileMode(locked.FullName, UnixFileMode.UserRead | UnixFileMode.UserWrite | UnixFileMode.UserExecute);
        }
    }

    [Fact]
    public void Fake_printer_switch_keeps_state_when_file_cannot_be_written()
    {
        var notADir = Path.Combine(_dir, "file");
        Directory.CreateDirectory(_dir);
        File.WriteAllText(notADir, "x");
        var sw = new FakePrinterSwitch(true, Path.Combine(notADir, "printer.json"));

        Assert.ThrowsAny<IOException>(() => sw.On = true);
        Assert.False(sw.On);
    }

    [Fact]
    public void Printer_feed_returns_every_print_since_last_poll()
    {
        var feed = new PrinterFeed();
        feed.Push("a");
        var seen = feed.Seq;
        feed.Push("b");
        feed.Push("c");
        Assert.Equal(["b", "c"], feed.After(seen).Items.Select(i => i.JobId));
        for (var i = 0; i < 30; i++) feed.Push($"x{i}");
        Assert.Equal(20, feed.After(0).Items.Count); // 오래된 건 버린다
    }

    [Theory]
    [InlineData(401, "Incorrect API key provided: sk-proj-****abcd", "API 키")]
    [InlineData(429, "Rate limit", "크레딧")]
    [InlineData(400, "Your request was rejected by the safety system", "안전 정책")]
    [InlineData(500, "upstream sk-abc123 broke", "sk-…")]
    public void Openai_error_text_never_leaks_key_and_tells_operator_what_to_do(int status, string upstream, string expected)
    {
        var text = Stylize.StylizeService.DescribeUpstream((HttpStatusCode)status, upstream);
        Assert.Contains(expected, text);
        Assert.DoesNotContain("abcd", text);
        Assert.DoesNotContain("abc123", text);
    }

    [Fact]
    public async Task Same_job_id_after_restart_is_refused_instead_of_printing_twice()
    {
        var state = Path.Combine(_dir, "shared-state");
        var jobId = Guid.NewGuid().ToString();
        using (var first = new PrintHostFactory { StateDirectory = state, KeepStateDirectory = true })
        {
            using var client = first.CreateApiClient();
            await PrintHostFactory.AuthenticateAsync(client);
            Assert.Equal(HttpStatusCode.Accepted, (await PostBlankJob(client, jobId)).StatusCode);
            await WaitRenderedAsync(client, jobId);
        }

        using var second = new PrintHostFactory { StateDirectory = state };
        using var again = second.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(again);
        var retry = await PostBlankJob(again, jobId);
        Assert.Equal(HttpStatusCode.Conflict, retry.StatusCode);
        Assert.Equal("JOB_ID_CONFLICT", await PrintHostFactory.ReadErrorCodeAsync(retry));
    }

    [Fact]
    public async Task Admin_flow_list_shows_print_state_from_disk_after_restart()
    {
        var state = Path.Combine(_dir, "flow-state");
        var jobId = Guid.NewGuid().ToString();
        using (var first = new PrintHostFactory { StateDirectory = state, KeepStateDirectory = true })
        {
            using var client = first.CreateApiClient();
            await PrintHostFactory.AuthenticateAsync(client);
            await PostBlankJob(client, jobId);
            await WaitRenderedAsync(client, jobId);
            await client.PostAsync("/api/flows/restart-flow-1/report", PrintHostFactory.JsonBody(
                new { schemaVersion = 1, step = "print", status = "ok", message = "접수", jobId }));
        }

        using var second = new PrintHostFactory { StateDirectory = state };
        using var again = second.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(again);
        var flows = await PrintHostFactory.ReadJsonAsync(await again.GetAsync("/api/admin/flows"));
        var print = flows.EnumerateArray().Single(f => f.GetProperty("flow").GetProperty("id").GetString() == "restart-flow-1")
            .GetProperty("prints")[0];
        Assert.Equal("rendered", print.GetProperty("state").GetString());
    }

    [Fact]
    public async Task Archive_reprint_of_corrupt_bitmap_is_refused_and_creates_no_job()
    {
        using var factory = new PrintHostFactory();
        using var client = factory.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(client);
        var day = factory.Clock.GetUtcNow().ToLocalTime().ToString("yyyy-MM-dd");
        var dir = Directory.CreateDirectory(Path.Combine(factory.StateDirectory, "archive", day));
        var name = "120000-000_s_j_bitmap-broken.json";
        File.WriteAllText(Path.Combine(dir.FullName, name),
            "{\"widthDots\":576,\"heightDots\":10,\"strideBytes\":72,\"data\":\"AAAA\",\"sourceDigest\":\"d\"}");

        var response = await client.PostAsync($"/api/admin/archive/{day}/{name}/reprint",
            PrintHostFactory.JsonBody(new { schemaVersion = 1, target = "current" }));

        Assert.Equal(HttpStatusCode.Conflict, response.StatusCode);
        var jobs = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/jobs"));
        Assert.Equal(0, jobs.GetArrayLength());
    }

    private static async Task<HttpResponseMessage> PostBlankJob(HttpClient client, string jobId)
    {
        var revision = (await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/printer-profile")))
            .GetProperty("profile").GetProperty("revision").GetString();
        const int stride = 576 / 8;
        return await client.PostAsync("/api/print-jobs", PrintHostFactory.JsonBody(new
        {
            schemaVersion = 1,
            clientJobId = jobId,
            profileId = "virtual-80mm-8dpmm",
            profileRevision = revision,
            bitmap = new { widthDots = 576, heightDots = 64, strideBytes = stride, bitOrder = "msb-first", blackBit = 1,
                dataBase64 = Convert.ToBase64String(new byte[stride * 64]) },
        }));
    }

    private static async Task WaitRenderedAsync(HttpClient client, string jobId)
    {
        for (var i = 0; i < 100; i++)
        {
            var job = await PrintHostFactory.ReadJsonAsync(await client.GetAsync($"/api/print-jobs/{jobId}"));
            if (job.GetProperty("state").GetString() == "rendered") return;
            await Task.Delay(50);
        }

        throw new TimeoutException("rendered가 되지 않았어요.");
    }

    private sealed class ThrowingHandler : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
            => throw new InvalidOperationException("연결 중 예상 못 한 오류");
    }
}

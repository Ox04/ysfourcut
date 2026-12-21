using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Time.Testing;
using YsFourcut.Host.Artifacts;
using YsFourcut.Host.Contracts;
using YsFourcut.Host.Jobs;
using YsFourcut.Host.Platform;
using YsFourcut.Host.Printing;
using YsFourcut.Host.Printing.Serial;
using YsFourcut.Host.Printing.Virtual;
using YsFourcut.Host.Profiles;
using YsFourcut.Host.Rendering;

namespace YsFourcut.Host.Tests;

public sealed class EscPosRasterEncoderTests
{
    private static PaperGeometry Paper(int content, int leading, int trailing, string cut)
        => new(content + 16, content, 8, leading, trailing, 8, 8, cut);

    private static DecodedBitmap Bitmap(int width, int height, Action<byte[], int>? paint = null)
    {
        var stride = (width + 7) / 8;
        var data = new byte[stride * height];
        paint?.Invoke(data, stride);
        return new DecodedBitmap(width, height, stride, data, "test");
    }

    [Fact]
    public void Centers_narrow_bitmap_feeds_and_cuts_once()
    {
        // 8x2, 좌상단 1dot만 검정. 인쇄 폭 24dot이면 왼쪽에 8dot 흰 여백이 붙는다.
        var bytes = EscPosRasterEncoder.Encode(
            Bitmap(8, 2, (d, _) => d[0] = 0x80),
            Paper(24, leading: 0, trailing: 300, CutStyles.Straight));

        byte[] expected =
        [
            0x1B, 0x40,
            0x1D, 0x76, 0x30, 0x00, 3, 0, 2, 0,
            0x00, 0x80, 0x00,
            0x00, 0x00, 0x00,
            0x1B, 0x4A, 255, 0x1B, 0x4A, 45,
            0x1D, 0x56, 0x42, 0x00,
        ];
        Assert.Equal(expected, bytes);
    }

    [Fact]
    public void Splits_tall_bitmap_into_bands_and_tear_does_not_cut()
    {
        var bytes = EscPosRasterEncoder.Encode(Bitmap(8, 300), Paper(8, 24, 0, CutStyles.Tear));

        // ESC @, ESC J 24, 첫 띠(255줄) 헤더
        Assert.Equal(new byte[] { 0x1B, 0x40, 0x1B, 0x4A, 24, 0x1D, 0x76, 0x30, 0x00, 1, 0, 255, 0 }, bytes[..13]);
        var second = 13 + 255;
        Assert.Equal(new byte[] { 0x1D, 0x76, 0x30, 0x00, 1, 0, 45, 0 }, bytes[second..(second + 8)]);
        Assert.Equal(second + 8 + 45, bytes.Length); // 절단 명령 없음
    }

    [Fact]
    public void Rejects_bitmap_wider_than_print_width_instead_of_shrinking()
        => Assert.Throws<ArgumentException>(
            () => EscPosRasterEncoder.Encode(Bitmap(32, 1), Paper(24, 0, 0, CutStyles.None)));
}

/// <summary>실제 렌더 worker + 가짜 포트로 실물 작업 상태 전환을 확인한다. 실제 프린터는 쓰지 않는다.</summary>
public sealed class SerialEscPosPrinterTests : IDisposable
{
    private static readonly PrinterProfile Hardware =
        PrinterProfileStore.LoadPresets(Path.Combine(AppContext.BaseDirectory, "Profiles"))
            .Single(p => p.ProfileId == "ahapos-cpp3000-80mm");

    private readonly string _stateDirectory = Directory.CreateTempSubdirectory("ys-serial-").FullName;

    public void Dispose() => Directory.Delete(_stateDirectory, recursive: true);

    [Fact]
    public void Hardware_preset_matches_measured_horizontal_geometry()
    {
        Assert.Equal(ProfileKinds.Hardware, Hardware.Kind);
        Assert.Equal((640, 576, 32), (Hardware.Paper.PaperWidthDots, Hardware.Paper.ContentWidthDots, Hardware.Paper.SideMarginDots));
    }

    [Fact]
    public async Task Sends_encoded_bytes_and_marks_submitted_not_printed()
    {
        var port = new RecordingStream();
        var job = await RunAsync(_ => port);

        Assert.Equal(PrintJobStates.Submitted, job.State);
        Assert.True(job.IsPhysical);
        Assert.False(job.QueueBusy);
        Assert.Equal(EscPosRasterEncoder.Encode(TestPattern.Create(576), Hardware.Paper), port.Written.ToArray());
        Assert.Equal(["content", "paper", "appearance"], job.PublishedArtifactKinds);
    }

    [Fact]
    public async Task Port_that_cannot_open_fails_before_submit()
    {
        var job = await RunAsync(_ => throw new IOException("no port"));

        Assert.Equal(PrintJobStates.FailedBeforeSubmit, job.State);
        Assert.Equal(ErrorCodes.PrinterNotFound, job.FailureCode);
        Assert.Empty(job.PublishedArtifactKinds);
    }

    [Fact]
    public async Task Bridge_that_cannot_open_port_fails_before_submit()
    {
        // WSL→Windows 다리는 쓰기 단계에서야 포트를 연다. 그 실패는 아무것도 보내지 않은 것이다.
        var job = await RunAsync(_ => new RecordingStream { FailAfterBytes = 0, FailWith = new PortOpenException("busy") });

        Assert.Equal(PrintJobStates.FailedBeforeSubmit, job.State);
        Assert.Equal(ErrorCodes.PrinterNotFound, job.FailureCode);
    }

    [Fact]
    public async Task Failure_mid_write_is_outcome_unknown_and_not_retried()
    {
        var port = new RecordingStream { FailAfterBytes = 4096 };
        var opens = 0;
        var job = await RunAsync(_ =>
        {
            opens++;
            return port;
        });

        Assert.Equal(PrintJobStates.OutcomeUnknown, job.State);
        Assert.Equal(ErrorCodes.PrintOutcomeUnknown, job.FailureCode);
        Assert.Equal(1, opens);
        Assert.Equal(4096, port.Written.Length);
    }

    [Fact]
    public async Task Fake_printer_switch_renders_without_opening_the_port()
    {
        var opens = 0;
        var job = await RunAsync(_ =>
        {
            opens++;
            return new RecordingStream();
        }, fakeOn: true);

        Assert.Equal(0, opens);
        Assert.Equal(PrintJobStates.Rendered, job.State);
        Assert.False(job.IsPhysical);
        Assert.Contains("appearance", job.PublishedArtifactKinds);
    }

    private async Task<PrintJob> RunAsync(Func<SerialPrinterOptions, Stream> openPort, bool fakeOn = false)
    {
        var host = new HostInfo(PrinterMode.Physical);
        var clock = new FakeTimeProvider(DateTimeOffset.UtcNow);
        var preview = new VirtualReceiptPrinter(
            host, RenderLimits.Default, new VirtualPrinterOptions(), NullLogger<VirtualReceiptPrinter>.Instance);
        var printer = new SerialEscPosPrinter(
            preview, new SerialPrinterOptions("COM-TEST"), openPort, NullLogger<SerialEscPosPrinter>.Instance);

        var fakeSwitch = new FakePrinterSwitch(available: true) { On = fakeOn };
        using var manager = new PrintJobManager(
            new SwitchingPrinterBackend(printer, preview, fakeSwitch),
            new InMemoryReceiptArtifactStore(clock, ArtifactCacheLimits.Default, NullLogger<InMemoryReceiptArtifactStore>.Instance),
            new PrintJobRecordStore(_stateDirectory, NullLogger<PrintJobRecordStore>.Instance),
            new VirtualFaultStore(),
            host,
            clock,
            NullLogger<PrintJobManager>.Instance);

        var jobId = Guid.NewGuid().ToString();
        var submission = manager.Submit("session", jobId, TestPattern.Create(576), Hardware, out var error);
        Assert.Null(error);

        var deadline = DateTime.UtcNow.AddSeconds(30);
        while (submission!.Job.QueueBusy && DateTime.UtcNow < deadline)
        {
            await Task.Delay(50);
        }

        return manager.Find("session", jobId)!;
    }

    private sealed class RecordingStream : MemoryStream
    {
        public int FailAfterBytes { get; init; } = int.MaxValue;

        public Exception FailWith { get; init; } = new TimeoutException("printer stopped accepting data");

        public MemoryStream Written { get; } = new();

        public override void Write(byte[] buffer, int offset, int count)
        {
            if (Written.Length + count > FailAfterBytes)
            {
                throw FailWith;
            }

            Written.Write(buffer, offset, count);
        }
    }
}

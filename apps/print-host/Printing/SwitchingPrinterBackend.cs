using YsFourcut.Host.Printing.Serial;
using YsFourcut.Host.Printing.Virtual;

namespace YsFourcut.Host.Printing;

/// <summary>
/// 관리자가 켜는 가짜 프린터. 켜져 있으면 실물 대신 가상 렌더러로 보낸다.
/// 설정 파일(config/printer.json)이 있으면 켬 상태를 저장해 재시작해도 유지한다.
/// </summary>
public sealed class FakePrinterSwitch
{
    private readonly string? _file;
    private volatile bool _on;

    public FakePrinterSwitch(bool available, string? file = null)
    {
        Available = available;
        _file = file;
        try
        {
            _on = available && file is not null && File.Exists(file)
                && System.Text.Json.JsonDocument.Parse(File.ReadAllText(file)).RootElement.GetProperty("fake").GetBoolean();
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or System.Text.Json.JsonException
            or KeyNotFoundException or InvalidOperationException)
        {
            _on = false; // 깨졌거나 못 읽는 파일이면 실물 출력(꺼짐)으로 시작한다.
        }
    }

    public bool Available { get; }

    /// <summary>
    /// 켬/끔. 파일에 먼저 쓰고 성공해야 바꾼다. 못 쓰면 IOException/UnauthorizedAccessException을 던지고 상태는 그대로다.
    /// </summary>
    public bool On
    {
        get => _on;
        set
        {
            var next = Available && value;
            if (_file is not null)
            {
                Directory.CreateDirectory(Path.GetDirectoryName(_file)!);
                File.WriteAllText(_file, next ? "{\"fake\":true}" : "{\"fake\":false}");
            }

            _on = next;
        }
    }
}

/// <summary>
/// 가짜 프린터 출력 알림. 화면 출력(가상 렌더)이 끝난 작업을 순번과 함께 남기면
/// 프린터 창(#printer)이 <c>GET /api/printer/feed</c>로 받아 간다. 누가 출력했든(부스·관리자·다시 출력) 같은 길이다.
/// </summary>
public sealed class PrinterFeed
{
    private const int Keep = 20;
    private readonly object _gate = new();
    private readonly List<(long Seq, string JobId)> _recent = [];
    private long _seq;

    public long Seq
    {
        get { lock (_gate) return _seq; }
    }

    public void Push(string clientJobId)
    {
        lock (_gate)
        {
            _recent.Add((++_seq, clientJobId));
            if (_recent.Count > Keep) _recent.RemoveAt(0);
        }
    }

    /// <summary>after 다음 출력들(오래된 것부터). 1초 사이에 두 장이 나와도 둘 다 받는다.</summary>
    public (long Seq, IReadOnlyList<(long Seq, string JobId)> Items) After(long after)
    {
        lock (_gate) return (_seq, [.. _recent.Where(r => r.Seq > after)]);
    }
}

/// <summary>
/// 실물 모드에서만 쓰인다. 작업을 만들 때 고른 모드(<see cref="PrinterBackendRequest.Mode"/>)대로 보내므로
/// 중간에 스위치를 바꿔도 기록된 모드와 실제 출력이 어긋나지 않는다. 같은 하드웨어 프로필·비트맵을 그대로 그린다.
/// </summary>
public sealed class SwitchingPrinterBackend(
    SerialEscPosPrinter real,
    VirtualReceiptPrinter fake,
    FakePrinterSwitch fakeSwitch) : IPrinterBackend
{
    public PrinterMode Mode => fakeSwitch.On ? PrinterMode.Virtual : PrinterMode.Physical;

    public Task<PrinterBackendResult> PrintAsync(PrinterBackendRequest request, CancellationToken cancellationToken)
        => (request.Mode ?? Mode) == PrinterMode.Virtual
            ? fake.PrintAsync(request, cancellationToken)
            : real.PrintAsync(request, cancellationToken);
}

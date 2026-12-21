using YsFourcut.Host.Printing.Serial;
using YsFourcut.Host.Printing.Virtual;

namespace YsFourcut.Host.Printing;

/// <summary>관리자가 켜는 가짜 프린터. 켜져 있으면 실물 대신 가상 렌더러로 보낸다(메모리에만, 재시작하면 꺼짐).</summary>
public sealed class FakePrinterSwitch(bool available)
{
    private volatile bool _on;

    public bool Available { get; } = available;

    public bool On
    {
        get => _on;
        set => _on = Available && value;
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

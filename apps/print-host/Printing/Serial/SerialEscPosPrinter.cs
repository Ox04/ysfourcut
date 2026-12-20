using System.IO.Ports;
using YsFourcut.Host.Contracts;
using YsFourcut.Host.Printing.Virtual;

namespace YsFourcut.Host.Printing.Serial;

public sealed record SerialPrinterOptions(string PortName)
{
    /// <summary>USB Virtual COM(CDC)은 속도를 무시한다. RS232로 연결할 때를 위해 셀프테스트 값 9600을 쓴다.</summary>
    public int BaudRate { get; init; } = 9600;

    /// <summary>프린터가 데이터를 받지 않을 때(용지 없음·전원 꺼짐) 쓰기를 포기하는 시간.</summary>
    public TimeSpan WriteTimeout { get; init; } = TimeSpan.FromSeconds(20);

    /// <summary>
    /// Windows: SerialPort로 직접 연다. WSL에서 COMn을 지정하면 Windows PowerShell 다리를 쓴다.
    /// 그 밖의 Linux는 /dev/ttyACM0 같은 장치 파일을 SerialPort로 연다.
    /// </summary>
    public static Stream OpenPort(SerialPrinterOptions options)
    {
        if (!OperatingSystem.IsWindows() && WslPowerShellPort.IsWindowsPortName(options.PortName))
        {
            return new WslPowerShellPort(options);
        }

        var port = new SerialPort(options.PortName, options.BaudRate, Parity.None, 8, StopBits.One)
        {
            Handshake = Handshake.None,
            WriteTimeout = (int)options.WriteTimeout.TotalMilliseconds,
        };
        port.Open();
        return port.BaseStream;
    }
}

/// <summary>
/// 90번에서 정한 실물 어댑터 하나. USB Virtual COM으로 ESC/POS 바이트를 직접 보낸다(드라이버·스풀러 없음).
/// 결과 화면용 PNG는 가상 렌더 worker로 먼저 만든 뒤, 렌더가 성공한 경우에만 프린터로 보낸다.
/// 이것은 미리보기 생성이지 가상↔실물 자동 대체가 아니다. 실패해도 다른 경로로 다시 보내지 않는다.
/// </summary>
public sealed class SerialEscPosPrinter(
    VirtualReceiptPrinter preview,
    SerialPrinterOptions options,
    Func<SerialPrinterOptions, Stream> openPort,
    ILogger<SerialEscPosPrinter> logger) : IPrinterBackend
{
    private const int WriteChunkBytes = 4096;

    public PrinterMode Mode => PrinterMode.Physical;

    public async Task<PrinterBackendResult> PrintAsync(PrinterBackendRequest request, CancellationToken cancellationToken)
    {
        var rendered = await preview.PrintAsync(request, cancellationToken);
        if (!rendered.Succeeded)
        {
            return rendered;
        }

        byte[] payload;
        try
        {
            payload = EscPosRasterEncoder.Encode(request.Bitmap, request.Profile.Paper);
        }
        catch (ArgumentException ex)
        {
            return PrinterBackendResult.Failure(ErrorCodes.PageSizeUnsupported, ex.Message, request.AppearanceSeed);
        }

        Stream port;
        try
        {
            port = openPort(options);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException or ArgumentException or InvalidOperationException)
        {
            logger.LogWarning("프린터 포트 {Port}를 열지 못했습니다: {Reason}", options.PortName, ex.GetType().Name);
            return PrinterBackendResult.Failure(
                ErrorCodes.PrinterNotFound,
                $"프린터 포트({options.PortName})를 열 수 없습니다. 연결과 전원을 확인해 주세요. 아무것도 출력하지 않았습니다.",
                request.AppearanceSeed);
        }

        // 여기부터는 일부 바이트가 이미 프린터로 갔을 수 있다. 실패해도 다시 보내지 않는다.
        try
        {
            // 동기 쓰기를 쓴다. SerialPort.WriteTimeout은 동기 Write에 확실히 적용된다.
            using (port)
            {
                for (var offset = 0; offset < payload.Length; offset += WriteChunkBytes)
                {
                    cancellationToken.ThrowIfCancellationRequested();
                    port.Write(payload, offset, Math.Min(WriteChunkBytes, payload.Length - offset));
                }

                port.Flush();
            }
        }
        catch (PortOpenException ex)
        {
            // 다리(WSL→Windows)는 포트를 실제로 여는 시점이 쓰기 단계다. 아무것도 보내지 않았음이 확실하다.
            logger.LogWarning("프린터 포트 {Port}를 열지 못했습니다: {Reason}", options.PortName, ex.Message);
            return PrinterBackendResult.Failure(
                ErrorCodes.PrinterNotFound,
                $"프린터 포트({options.PortName})를 열 수 없습니다. 연결과 전원을 확인해 주세요. 아무것도 출력하지 않았습니다.",
                request.AppearanceSeed);
        }
        catch (Exception ex) when (ex is IOException or TimeoutException or OperationCanceledException or InvalidOperationException)
        {
            logger.LogWarning("프린터로 보내는 중 중단: {Reason}", ex.GetType().Name);
            return PrinterBackendResult.Failure(
                    ErrorCodes.PrintOutcomeUnknown,
                    "프린터로 보내다가 멈췄습니다. 일부가 출력되었을 수 있으니 종이를 확인해 주세요. 자동으로 다시 보내지 않습니다.",
                    request.AppearanceSeed)
                with { OutcomeUnknown = true };
        }

        logger.LogInformation("프린터 포트 {Port}로 {Bytes}바이트를 보냈습니다.", options.PortName, payload.Length);
        return rendered;
    }
}

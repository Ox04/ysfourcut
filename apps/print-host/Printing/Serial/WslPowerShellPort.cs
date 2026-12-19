using System.Diagnostics;
using System.Text.RegularExpressions;

namespace YsFourcut.Host.Printing.Serial;

/// <summary>포트를 열지 못해 아무 바이트도 보내지 않았음이 확실한 실패.</summary>
public sealed class PortOpenException(string message) : IOException(message);

/// <summary>
/// WSL에서 Windows의 COM 포트로 쓰는 다리. 바이트를 모았다가 Flush 때 서명된 Windows PowerShell 한 번에 넘긴다.
/// 이 노트북은 Smart App Control이 서명 없는 Windows 실행 파일을 막아 호스트를 Windows에서 띄울 수 없다(91번 기록).
/// PowerShell은 포트를 연 뒤 받은 바이트를 그대로 쓴다. 스크립트에 사진·바이트를 인자로 넣지 않고 표준 입력으로만 보낸다.
/// </summary>
public sealed partial class WslPowerShellPort : Stream
{
    // 종료 코드 2 = 포트 열기 실패(아무것도 보내지 않음). 그 외 0이 아닌 값 = 쓰는 중 실패.
    private const string ScriptTemplate =
        "$ErrorActionPreference='Stop';" +
        "$ms=New-Object IO.MemoryStream;[Console]::OpenStandardInput().CopyTo($ms);$b=$ms.ToArray();" +
        "$p=New-Object IO.Ports.SerialPort '{PORT}',{BAUD},'None',8,'One';$p.Handshake='None';$p.WriteTimeout={TIMEOUT};" +
        "try{$p.Open()}catch{[Console]::Error.WriteLine('open failed');exit 2};" +
        "try{for($i=0;$i -lt $b.Length;$i+=4096){$p.Write($b,$i,[Math]::Min(4096,$b.Length-$i))};$p.BaseStream.Flush()}" +
        "catch{[Console]::Error.WriteLine('write failed');exit 3}finally{$p.Close()}";

    private readonly SerialPrinterOptions _options;
    private readonly MemoryStream _buffer = new();
    private bool _sent;

    public WslPowerShellPort(SerialPrinterOptions options)
    {
        if (!WindowsComPort().IsMatch(options.PortName))
        {
            throw new ArgumentException($"Windows COM 포트 이름이 아닙니다: '{options.PortName}'");
        }

        _options = options;
    }

    public static bool IsWindowsPortName(string portName) => WindowsComPort().IsMatch(portName);

    public override void Write(byte[] buffer, int offset, int count) => _buffer.Write(buffer, offset, count);

    /// <summary>모은 바이트를 한 번만 보낸다. 같은 스트림으로 두 번 보내지 않는다.</summary>
    public override void Flush()
    {
        if (_sent)
        {
            return;
        }

        _sent = true;
        var script = ScriptTemplate
            .Replace("{PORT}", _options.PortName, StringComparison.Ordinal)
            .Replace("{BAUD}", _options.BaudRate.ToString(System.Globalization.CultureInfo.InvariantCulture), StringComparison.Ordinal)
            .Replace("{TIMEOUT}", ((int)_options.WriteTimeout.TotalMilliseconds).ToString(System.Globalization.CultureInfo.InvariantCulture), StringComparison.Ordinal);

        var start = new ProcessStartInfo("powershell.exe")
        {
            RedirectStandardInput = true,
            RedirectStandardError = true,
            RedirectStandardOutput = true,
            UseShellExecute = false,
        };
        start.ArgumentList.Add("-NoProfile");
        start.ArgumentList.Add("-NonInteractive");
        start.ArgumentList.Add("-Command");
        start.ArgumentList.Add(script);

        Process process;
        try
        {
            process = Process.Start(start) ?? throw new PortOpenException("powershell.exe를 시작하지 못했습니다.");
        }
        catch (System.ComponentModel.Win32Exception ex)
        {
            throw new PortOpenException("powershell.exe를 찾지 못했습니다: " + ex.Message);
        }

        using (process)
        {
            var stderr = process.StandardError.ReadToEndAsync();
            _ = process.StandardOutput.ReadToEndAsync();
            _buffer.Position = 0;
            _buffer.CopyTo(process.StandardInput.BaseStream);
            process.StandardInput.Close();

            // PowerShell 시작 시간 + 쓰기 제한 시간 안에 끝나야 한다.
            if (!process.WaitForExit(_options.WriteTimeout + TimeSpan.FromSeconds(15)))
            {
                process.Kill(entireProcessTree: true);
                throw new TimeoutException("Windows 포트 쓰기가 제한 시간 안에 끝나지 않았습니다.");
            }

            switch (process.ExitCode)
            {
                case 0:
                    return;
                case 2:
                    throw new PortOpenException($"Windows 포트 {_options.PortName}를 열지 못했습니다.");
                default:
                    throw new IOException($"Windows 포트 쓰기 실패(종료 코드 {process.ExitCode}): {stderr.Result.Trim()}");
            }
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _buffer.Dispose();
        }

        base.Dispose(disposing);
    }

    public override bool CanRead => false;
    public override bool CanSeek => false;
    public override bool CanWrite => true;
    public override long Length => throw new NotSupportedException();
    public override long Position { get => throw new NotSupportedException(); set => throw new NotSupportedException(); }
    public override int Read(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
    public override void SetLength(long value) => throw new NotSupportedException();

    [GeneratedRegex("^COM[0-9]{1,3}$")]
    private static partial Regex WindowsComPort();
}

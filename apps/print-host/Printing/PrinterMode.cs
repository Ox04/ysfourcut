namespace YsFourcut.Host.Printing;

public enum PrinterMode
{
    Virtual,
    Physical,
}

public static class PrinterModeNames
{
    public const string Virtual = "virtual";
    public const string Physical = "physical";

    public static string ToApiValue(this PrinterMode mode)
        => mode == PrinterMode.Physical ? Physical : Virtual;
}

/// <summary>
/// 서버 시작 설정에서 출력 모드를 정한다. 클라이언트가 요청마다 실제 출력을 지정할 수 없다.
/// 91번에서 실물 경로가 GDI가 아닌 시리얼 ESC/POS로 정해져 Linux/WSL에서도 physical을 허용한다
/// (WSL은 Windows COM 포트를 PowerShell 다리로 쓴다). 자동으로 다른 모드로 바꾸지 않는다.
/// </summary>
public static class PrinterModeResolver
{
    public static PrinterMode Resolve(string? configuredMode)
    {
        var value = string.IsNullOrWhiteSpace(configuredMode)
            ? PrinterModeNames.Virtual
            : configuredMode.Trim().ToLowerInvariant();

        return value switch
        {
            PrinterModeNames.Virtual => PrinterMode.Virtual,
            PrinterModeNames.Physical => PrinterMode.Physical,
            _ => throw new PrinterModeUnsupportedException(
                $"알 수 없는 PrinterMode 값입니다: '{configuredMode}'. virtual 또는 physical만 사용합니다."),
        };
    }
}

public sealed class PrinterModeUnsupportedException(string message) : Exception(message);

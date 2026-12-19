using YsFourcut.Host.Jobs;
using YsFourcut.Host.Profiles;

namespace YsFourcut.Host.Printing.Serial;

/// <summary>
/// 최종 1비트 비트맵 한 장을 ESC/POS 바이트 한 묶음으로 바꾼다. 픽셀은 다시 크롭·축소·디더링하지 않는다.
/// 이미지 명령은 CPP-3000에서 작은 패턴으로 실측 확인한 `GS v 0`(일반 배율)만 쓴다.
/// 비트맵이 인쇄 폭보다 좁으면 가운데에 흰색으로 채워 놓고, 넓으면 거부한다(자동 축소 금지).
/// </summary>
public static class EscPosRasterEncoder
{
    // ponytail: 띠 높이는 고정값. 긴 스트립에서 장치 버퍼 문제가 보이면 실측으로 줄인다.
    public const int BandRows = 255;

    public static byte[] Encode(DecodedBitmap bitmap, PaperGeometry paper)
    {
        if (bitmap.WidthDots > paper.ContentWidthDots)
        {
            throw new ArgumentException(
                $"비트맵 폭 {bitmap.WidthDots}dot이 인쇄 폭 {paper.ContentWidthDots}dot보다 큽니다.", nameof(bitmap));
        }

        if (paper.ContentWidthDots % 8 != 0)
        {
            throw new ArgumentException("인쇄 폭은 8dot 단위여야 합니다.", nameof(paper));
        }

        var outStride = paper.ContentWidthDots / 8;
        var leftPad = (paper.ContentWidthDots - bitmap.WidthDots) / 2;

        using var output = new MemoryStream();
        output.Write([0x1B, 0x40]); // ESC @ 초기화
        WriteFeed(output, paper.LeadingFeedDots);

        var row = new byte[outStride];
        for (var top = 0; top < bitmap.HeightDots; top += BandRows)
        {
            var rows = Math.Min(BandRows, bitmap.HeightDots - top);
            output.Write([0x1D, 0x76, 0x30, 0x00,
                (byte)(outStride & 0xFF), (byte)(outStride >> 8),
                (byte)(rows & 0xFF), (byte)(rows >> 8)]);

            for (var y = top; y < top + rows; y++)
            {
                Array.Clear(row);
                var source = bitmap.Data.AsSpan(y * bitmap.StrideBytes, bitmap.StrideBytes);
                for (var x = 0; x < bitmap.WidthDots; x++)
                {
                    if ((source[x >> 3] & (0x80 >> (x & 7))) != 0)
                    {
                        var dx = x + leftPad;
                        row[dx >> 3] |= (byte)(0x80 >> (dx & 7));
                    }
                }

                output.Write(row);
            }
        }

        WriteFeed(output, paper.TrailingFeedDots);

        // 드라이버를 거치지 않으므로 커팅 명령은 여기 한 번뿐이다. tear/none은 커팅하지 않는다.
        if (paper.CutStyle == CutStyles.Straight)
        {
            output.Write([0x1D, 0x56, 0x42, 0x00]); // GS V 66 0: 이송 없이 전체 절단
        }

        return output.ToArray();
    }

    /// <summary>ESC J n: n dot 만큼 종이를 올린다. n은 한 번에 255까지다.</summary>
    private static void WriteFeed(Stream output, int dots)
    {
        while (dots > 0)
        {
            var step = Math.Min(dots, 255);
            output.Write([0x1B, 0x4A, (byte)step]);
            dots -= step;
        }
    }
}

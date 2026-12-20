using System.Security.Cryptography;
using YsFourcut.Host.Jobs;

namespace YsFourcut.Host.Printing;

/// <summary>
/// 실물 검수용 인공 패턴(사진 아님). 종이에서 폭 잘림·뒤집힘·dot 뭉개짐을 눈으로 확인한다.
/// 바깥 테두리, 좌상단 채움 사각형(방향), 64dot 눈금, 4dot 간격 1dot 세로선, 8dot 체커보드,
/// 그리고 세로 해상도 확인용 64x64 정사각형.
/// </summary>
public static class TestPattern
{
    public const int HeightDots = 320;

    public static DecodedBitmap Create(int widthDots)
    {
        var stride = (widthDots + 7) / 8;
        var data = new byte[stride * HeightDots];

        for (var y = 0; y < HeightDots; y++)
        {
            for (var x = 0; x < widthDots; x++)
            {
                var black =
                    y < 2 || y >= HeightDots - 2 || x < 2 || x >= widthDots - 2 ||
                    (x < 64 && y < 32) ||
                    (x % 64 == 0 && y >= HeightDots - 24) ||
                    (x >= 96 && x < 224 && y >= 48 && y < 112 && x % 4 == 0) ||
                    (x >= 256 && x < 384 && y >= 48 && y < 112 && ((x / 8) + (y / 8)) % 2 == 0) ||
                    (x >= 96 && x < 160 && y >= 160 && y < 224 && (x is 96 or 159 || y is 160 or 223));

                if (black)
                {
                    data[(y * stride) + (x >> 3)] |= (byte)(0x80 >> (x & 7));
                }
            }
        }

        return new DecodedBitmap(
            widthDots, HeightDots, stride, data, "sha256-" + Convert.ToHexStringLower(SHA256.HashData(data)));
    }
}

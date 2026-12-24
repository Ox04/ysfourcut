using System.Net;
using YsFourcut.Host.Share;
using YsFourcut.Host.Tests.Support;

namespace YsFourcut.Host.Tests;

public sealed class ShareTests
{
    [Fact]
    public void Presign_matches_aws_documented_example()
    {
        // AWS S3 SigV4 문서의 쿼리 서명 예시(examplebucket/test.txt, 2013-05-24, 86400초).
        var url = SigV4.Presign("GET", "examplebucket.s3.amazonaws.com", "/test.txt", "us-east-1",
            "AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            new DateTimeOffset(2013, 5, 24, 0, 0, 0, TimeSpan.Zero), TimeSpan.FromSeconds(86400));
        Assert.EndsWith("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404", url);
    }

    [Fact]
    public async Task Share_without_r2_keys_is_not_configured()
    {
        using var factory = new PrintHostFactory();
        using var client = factory.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(client);
        var body = new { schemaVersion = 1, kind = "art", contentType = "image/png", dataBase64 = Convert.ToBase64String([1, 2, 3]) };

        var bad = await client.PostAsync("/api/share", PrintHostFactory.JsonBody(body));
        if (Environment.GetEnvironmentVariable("R2_BUCKET") is null)
        {
            Assert.Equal(HttpStatusCode.ServiceUnavailable, bad.StatusCode);
        }

        var wrongKind = await client.PostAsync("/api/share", PrintHostFactory.JsonBody(new { schemaVersion = 1, kind = "x", contentType = "image/png", dataBase64 = "AQ==" }));
        Assert.Equal(HttpStatusCode.BadRequest, wrongKind.StatusCode);
    }
}

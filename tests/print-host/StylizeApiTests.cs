using System.Net;
using YsFourcut.Host.Tests.Support;

namespace YsFourcut.Host.Tests;

/// <summary>93번: AI 그림체 변환은 관리자가 켜야만 동작하고, 켜면 사진 한 장을 돌려준다.</summary>
public sealed class StylizeApiTests
{
    [Fact]
    public async Task Stylize_is_off_until_admin_enables_it()
    {
        using var factory = new PrintHostFactory { StylizeProvider = "fake" };
        using var client = factory.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(client);
        var photo = Convert.ToBase64String([0xFF, 0xD8, 0xFF, 1, 2, 3]);
        object Request() => new { schemaVersion = 1, styleId = "mascot", imageBase64 = photo };

        var info = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/stylize"));
        Assert.False(info.GetProperty("enabled").GetBoolean());
        Assert.Equal(5, info.GetProperty("styles").GetArrayLength());

        var off = await client.PostAsync("/api/stylize", PrintHostFactory.JsonBody(Request()));
        Assert.Equal(HttpStatusCode.Conflict, off.StatusCode);

        var admin = await PrintHostFactory.ReadJsonAsync(await client.PutAsync(
            "/api/admin/stylize", PrintHostFactory.JsonBody(new { schemaVersion = 1, enabled = true, quality = "low" })));
        Assert.True(admin.GetProperty("enabled").GetBoolean());
        Assert.Equal("low", admin.GetProperty("quality").GetString());

        var done = await PrintHostFactory.ReadJsonAsync(await client.PostAsync("/api/stylize", PrintHostFactory.JsonBody(Request())));
        Assert.Equal(photo, done.GetProperty("imageBase64").GetString());

        var status = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/admin/status"));
        Assert.True(status.GetProperty("events")[0].GetProperty("ok").GetBoolean());

        // 알 수 없는 그림체와 잘못된 품질은 거부한다.
        var bad = await client.PutAsync("/api/admin/stylize", PrintHostFactory.JsonBody(new { schemaVersion = 1, quality = "ultra" }));
        Assert.Equal(HttpStatusCode.BadRequest, bad.StatusCode);
    }
}

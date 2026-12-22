using System.Net;
using YsFourcut.Host.Tests.Support;

namespace YsFourcut.Host.Tests;

/// <summary>94번: 리모컨 명령은 부스가 처음 본 번호 이후만 받고, 부스 상태는 마지막 값을 돌려준다.</summary>
public sealed class RemoteApiTests
{
    [Fact]
    public async Task Booth_sees_only_commands_after_it_attached()
    {
        using var factory = new PrintHostFactory();
        using var client = factory.CreateApiClient();
        await PrintHostFactory.AuthenticateAsync(client);
        object Command(string name, string? arg = null) => new { schemaVersion = 1, command = name, arg };

        await client.PostAsync("/api/remote/commands", PrintHostFactory.JsonBody(Command("start")));
        var attach = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/remote/commands"));
        var last = attach.GetProperty("last").GetInt64();
        Assert.Equal(0, attach.GetProperty("commands").GetArrayLength());

        await client.PostAsync("/api/remote/commands", PrintHostFactory.JsonBody(Command("style", "mascot")));
        var next = await PrintHostFactory.ReadJsonAsync(await client.GetAsync($"/api/remote/commands?after={last}"));
        var only = Assert.Single(next.GetProperty("commands").EnumerateArray());
        Assert.Equal("style", only.GetProperty("command").GetString());
        Assert.Equal("mascot", only.GetProperty("arg").GetString());

        var bad = await client.PostAsync("/api/remote/commands", PrintHostFactory.JsonBody(Command("format-disk")));
        Assert.Equal(HttpStatusCode.BadRequest, bad.StatusCode);

        var offline = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/remote/state"));
        Assert.False(offline.GetProperty("boothOnline").GetBoolean());
        var put = await client.PutAsync("/api/remote/state",
            PrintHostFactory.JsonBody(new { schemaVersion = 1, state = new { step = "edit" } }));
        Assert.Equal(HttpStatusCode.NoContent, put.StatusCode);
        var online = await PrintHostFactory.ReadJsonAsync(await client.GetAsync("/api/remote/state"));
        Assert.True(online.GetProperty("boothOnline").GetBoolean());
        Assert.Equal("edit", online.GetProperty("state").GetProperty("step").GetString());
    }
}

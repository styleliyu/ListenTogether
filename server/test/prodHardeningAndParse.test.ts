import test from "node:test"
import assert from "node:assert/strict"
import { extractFirstHttpUrl, isPrivateOrReservedIp, isShortLinkUrl, assertSafePublicUrl, UnsafeUrlError } from "../src/utils/safeFetch"
import { withRoomLock, getRoomPlayEpoch, bumpRoomPlayEpoch, clearRoomPlayEpoch } from "../src/utils/roomLock"
import { parseMusicResourceWithAdapters } from "../src/music/adapters"
import { judgeIsCdnLink, parseHtml, parseRssFeed } from "../src/parseText"
import { isAllowedWsOrigin } from "../src/websocket/originGuard"
import { buildPlaybackUpdate } from "../src/playbackService"
import { broadcaster } from "../src/websocket/broadcaster"
import type { PtWebSocket, Room } from "../src/types"

test("extractFirstHttpUrl handles NetEase, Xiaoyuzhou, and punctuation-wrapped share text", () => {
  assert.equal(
    extractFirstHttpUrl("分享周杰伦的单曲《晴天》: https://y.music.163.com/m/song?id=186016&userid=1234 (来自@网易云音乐)"),
    "https://y.music.163.com/m/song?id=186016&userid=1234"
  )
  assert.equal(
    extractFirstHttpUrl("我在小宇宙收听这期播客，推荐给你：https://www.xiaoyuzhoufm.com/episode/65a1b2c3d4e5f6a7b8c9d0e1）。"),
    "https://www.xiaoyuzhoufm.com/episode/65a1b2c3d4e5f6a7b8c9d0e1"
  )
  assert.equal(
    extractFirstHttpUrl("短链分享 https://163cn.tv/abcXYZ！快听"),
    "https://163cn.tv/abcXYZ"
  )
  assert.equal(extractFirstHttpUrl("这里没有任何链接"), "")
  assert.equal(extractFirstHttpUrl("javascript:alert(1)"), "")
})

test("SSRF guard blocks private, loopback, link-local, metadata, and credentialed URLs", async () => {
  for (const ip of ["127.0.0.1", "10.0.0.5", "172.16.0.1", "192.168.1.10", "169.254.169.254", "0.0.0.0", "::1", "fc00::1", "fe80::1", "::ffff:127.0.0.1"]) {
    assert.equal(isPrivateOrReservedIp(ip), true, `expected private: ${ip}`)
  }
  assert.equal(isPrivateOrReservedIp("8.8.8.8"), false)
  assert.equal(isPrivateOrReservedIp("1.1.1.1"), false)

  for (const bad of [
    "http://127.0.0.1:3001/health",
    "http://localhost:8080/admin",
    "http://169.254.169.254/latest/meta-data/",
    "http://10.0.0.1/secret",
    "http://[::1]:3001/",
    "http://user:pass@example.com/a.mp3",
    "file:///etc/passwd"
  ]) {
    await assert.rejects(() => assertSafePublicUrl(bad), UnsafeUrlError, `expected reject: ${bad}`)
  }
})

test("short link detector identifies common music and podcast short domains", () => {
  assert.equal(isShortLinkUrl("https://163cn.tv/AbCd123"), true)
  assert.equal(isShortLinkUrl("https://xyzfm.link/abcdef"), true)
  assert.equal(isShortLinkUrl("https://c6.y.qq.com/base/fcgi-bin/u?__=abc"), true)
  assert.equal(isShortLinkUrl("https://music.163.com/#/song?id=123"), false)
})

test("netease adapter parses tracks, mobile links, playlists, and podcast programs", () => {
  assert.deepEqual(
    parseMusicResourceWithAdapters("https://music.163.com/#/song?id=186016"),
    { platform: "netease", kind: "track", id: "186016", linkUrl: "https://music.163.com/#/song?id=186016" }
  )
  assert.deepEqual(
    parseMusicResourceWithAdapters("https://y.music.163.com/m/song?id=186016"),
    { platform: "netease", kind: "track", id: "186016", linkUrl: "https://y.music.163.com/m/song?id=186016" }
  )
  assert.deepEqual(
    parseMusicResourceWithAdapters("https://music.163.com/#/program?id=2512345678"),
    { platform: "netease", kind: "program", id: "2512345678", linkUrl: "https://music.163.com/#/program?id=2512345678" }
  )
  assert.deepEqual(
    parseMusicResourceWithAdapters("https://y.music.163.com/m/dj?id=2512345678"),
    { platform: "netease", kind: "program", id: "2512345678", linkUrl: "https://y.music.163.com/m/dj?id=2512345678" }
  )
  assert.deepEqual(
    parseMusicResourceWithAdapters("https://music.163.com/playlist?id=3778678"),
    { platform: "netease", kind: "playlist", id: "3778678", linkUrl: "https://music.163.com/playlist?id=3778678" }
  )
})

test("judgeIsCdnLink supports extended direct audio extensions", () => {
  for (const ext of ["mp3", "m4a", "aac", "wav", "ogg", "flac", "opus"]) {
    assert.equal(judgeIsCdnLink(`https://cdn.example.com/audio/track.${ext}?token=123`), true)
  }
  assert.equal(judgeIsCdnLink("https://cdn.example.com/page.html"), false)
})

test("parseHtml extracts Xiaoyuzhou episode from __NEXT_DATA__ and generic JSON-LD", () => {
  const xyzHtml = `<!doctype html><html><head><title>小宇宙</title></head><body>
    <script id="__NEXT_DATA__" type="application/json">${JSON.stringify({
      props: {
        pageProps: {
          episode: {
            eid: "ep123",
            title: "夜晚聊天室",
            enclosure: { url: "https://media.xyzcdn.net/ep123.m4a" },
            shownotes: "<p>一起聊聊音乐</p>",
            image: { picUrl: "https://image.xyzcdn.net/cover.jpg" },
            podcast: { pid: "pod1", title: "安静电台" }
          }
        }
      }
    })}</script>
  </body></html>`

  const res = parseHtml(xyzHtml, "https://www.xiaoyuzhoufm.com/episode/ep123")
  assert.equal(res.code, "0000")
  assert.equal(res.data?.sourceType, "xiaoyuzhou")
  assert.equal(res.data?.audioUrl, "https://media.xyzcdn.net/ep123.m4a")
  assert.equal(res.data?.title, "夜晚聊天室")
  assert.equal(res.data?.seriesName, "安静电台")
  assert.equal(res.data?.queue?.items.length, 1)

  const ldHtml = `<!doctype html><html><head><title>Fallback</title>
    <script type="application/ld+json">${JSON.stringify({
      "@type": "PodcastEpisode",
      name: "技术播客第1期",
      associatedMedia: { contentUrl: "https://cdn.example.com/ep1.mp3" },
      partOfSeries: { name: "代码夜谈" }
    })}</script></head><body></body></html>`

  const ldRes = parseHtml(ldHtml, "https://podcast.example.com/ep1")
  assert.equal(ldRes.code, "0000")
  assert.equal(ldRes.data?.audioUrl, "https://cdn.example.com/ep1.mp3")
  assert.equal(ldRes.data?.title, "技术播客第1期")
  assert.equal(ldRes.data?.seriesName, "代码夜谈")
})

test("parseRssFeed parses standard podcast RSS XML into playable queue", () => {
  const xml = `<?xml version="1.0" encoding="UTF-8"?>
  <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
    <channel>
      <title>静听播客</title>
      <link>https://example.com/podcast</link>
      <itunes:image href="https://example.com/cover.jpg"/>
      <item>
        <title>第一集：出发</title>
        <guid>g1</guid>
        <enclosure url="https://cdn.example.com/ep1.mp3" type="audio/mpeg" length="1024"/>
        <description><![CDATA[<p>第一集简介</p>]]></description>
      </item>
      <item>
        <title>第二集：重逢</title>
        <guid>g2</guid>
        <enclosure url="https://cdn.example.com/ep2.m4a" type="audio/mp4" length="2048"/>
      </item>
    </channel>
  </rss>`

  const res = parseRssFeed(xml, "https://example.com/rss.xml")
  assert.equal(res.code, "0000")
  assert.equal(res.data?.title, "第一集：出发")
  assert.equal(res.data?.seriesName, "静听播客")
  assert.equal(res.data?.audioUrl, "https://cdn.example.com/ep1.mp3")
  assert.equal(res.data?.queue?.items.length, 2)
  assert.equal(res.data?.queue?.items[1]?.audioUrl, "https://cdn.example.com/ep2.m4a")
})

test("withRoomLock serializes concurrent writes per room without losing updates", async () => {
  let counter = 0
  await Promise.all(
    Array.from({ length: 20 }, () =>
      withRoomLock("room-lock-test", async () => {
        const snapshot = counter
        await new Promise(resolve => setTimeout(resolve, 2))
        counter = snapshot + 1
      })
    )
  )
  assert.equal(counter, 20)

  assert.equal(getRoomPlayEpoch("room-epoch-test"), 1)
  assert.equal(bumpRoomPlayEpoch("room-epoch-test"), 2)
  clearRoomPlayEpoch("room-epoch-test")
  assert.equal(getRoomPlayEpoch("room-epoch-test"), 1)
})

test("isAllowedWsOrigin enforces CORS_ORIGIN and same-host policy", () => {
  assert.equal(isAllowedWsOrigin("https://evil.example.com", "podcast.still-fantasy.com", "https://podcast.still-fantasy.com"), false)
  assert.equal(isAllowedWsOrigin("https://podcast.still-fantasy.com", "podcast.still-fantasy.com", "https://podcast.still-fantasy.com"), true)
  assert.equal(isAllowedWsOrigin("https://any.example.com", "localhost:3001", "*"), true)
  assert.equal(isAllowedWsOrigin(undefined, "podcast.still-fantasy.com", "https://podcast.still-fantasy.com"), true)
})

test("buildPlaybackUpdate uses server clock instead of client timestamp and clamps negative contentStamp", () => {
  const room = {
    _id: "r1",
    content: { infoType: "podcast", audioUrl: "https://cdn.example.com/a.mp3" },
    oState: "OK",
    playStatus: "PAUSED",
    speedRate: "1",
    contentStamp: 0,
    operateStamp: 1000,
    operator: "g1",
    createStamp: 1000,
    owner: "c1",
    participants: []
  } satisfies Room

  const serverNow = 1700000000000
  const { patch, roomStatus } = buildPlaybackUpdate({
    room,
    roomId: "r1",
    req: {
      operateType: "SET_PLAYER",
      roomId: "r1",
      "x-pt-local-id": "c1",
      "x-pt-stamp": 9999999999999,
      playStatus: "PLAYING",
      speedRate: "1",
      contentStamp: -500
    },
    guestId: "g1",
    isOwner: true,
    defaultRoomCfg: { everyoneCanOperatePlayer: "Y" },
    serverNow,
    playEpoch: 3
  })

  assert.equal(patch.operateStamp, serverNow)
  assert.equal(patch.contentStamp, 0)
  assert.equal(roomStatus.operateStamp, serverNow)
  assert.equal(roomStatus.playEpoch, 3)
})

test("broadcaster isolates rooms and evicts slow consumers exceeding bufferedAmount cap", () => {
  const sentA: string[] = []
  const sentB: string[] = []
  let slowClosedCode = 0

  const sockA = {
    readyState: 1,
    bufferedAmount: 0,
    clientId: "uA",
    send: (msg: string) => sentA.push(msg),
    close: () => undefined,
    terminate: () => undefined
  } as unknown as PtWebSocket

  const sockSlow = {
    readyState: 1,
    bufferedAmount: 5 * 1024 * 1024,
    clientId: "uSlow",
    send: () => { throw new Error("should not send to slow consumer") },
    close: (code: number) => { slowClosedCode = code },
    terminate: () => undefined
  } as unknown as PtWebSocket

  const sockB = {
    readyState: 1,
    bufferedAmount: 0,
    clientId: "uB",
    send: (msg: string) => sentB.push(msg),
    close: () => undefined,
    terminate: () => undefined
  } as unknown as PtWebSocket

  broadcaster.add(sockA)
  broadcaster.add(sockSlow)
  broadcaster.add(sockB)
  broadcaster.joinRoom(sockA, "room-A")
  broadcaster.joinRoom(sockSlow, "room-A")
  broadcaster.joinRoom(sockB, "room-B")

  broadcaster.broadcastToRoom("room-A", { responseType: "HEARTBEAT" })
  assert.equal(sentA.length, 1)
  assert.equal(sentB.length, 0)
  assert.equal(slowClosedCode, 4008)

  broadcaster.closeRoom("room-A")
  broadcaster.closeRoom("room-B")
})

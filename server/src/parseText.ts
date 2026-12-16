import axios from "axios"
import * as cheerio from "cheerio"
import crypto from "crypto"
import type { ContentData, QueueItem, RequestContext, RequestRes, RoomQueue } from "./types"
import { parseMusicLink } from "./music/musicAdapter"
import {
  assertSafePublicUrl,
  extractFirstHttpUrl,
  isShortLinkUrl,
  resolveRedirectUrl,
  safeFetchText,
  UnsafeUrlError
} from "./utils/safeFetch"

type CheerioAPI = ReturnType<typeof cheerio.load>

const MAX_FETCH_MILLI = 8000
const WX_AUDIO_URL = "https://res.wx.qq.com/voice/getvoice?mediaid="
const XIMALAYA_API_ORIGIN = "https://api.ximalaya.com"
const PARSE_LIMIT_WINDOW_MS = 10 * 1000
const PARSE_LIMIT_PER_IP = 5
const PARSE_LIMIT_GLOBAL = 20
const MAX_RSS_QUEUE_ITEMS = 30

const parseTextIpHits = new Map<string, number[]>()
let parseTextGlobalHits: number[] = []

export async function handleParseText(ctx: RequestContext): Promise<RequestRes<ContentData>> {
  const err = checkEntry(ctx)
  if (err) return err
  const limitErr = checkParseTextRateLimit(ctx)
  if (limitErr) return limitErr

  const rawInput = String(ctx.body.link || "").trim()
  const extracted = extractFirstHttpUrl(rawInput)
  if (!extracted) {
    return {
      code: "E4000",
      showMsg: "未检测到有效的 http 或 https 链接，请粘贴完整链接或 App 分享文案。"
    }
  }

  let link = extracted
  const isDirectAudio = judgeIsCdnLink(link)
  try {
    await assertSafePublicUrl(link, { skipDns: isDirectAudio })
  } catch (e) {
    return {
      code: "E4000",
      showMsg: e instanceof UnsafeUrlError ? e.message : "链接无效或不允许解析。"
    }
  }

  if (isDirectAudio) {
    return {
      code: "0000",
      data: buildDirectAudioContent(link)
    }
  }

  // Expand short links (e.g. 163cn.tv, xyzfm.link, c6.y.qq.com, xima.tv, apple.co) before platform dispatch
  if (isShortLinkUrl(link)) {
    try {
      link = await resolveRedirectUrl(link, MAX_FETCH_MILLI)
      if (judgeIsCdnLink(link)) {
        return { code: "0000", data: buildDirectAudioContent(link) }
      }
    } catch (e) {
      if (e instanceof UnsafeUrlError) {
        return { code: "E4000", showMsg: e.message }
      }
      // Fall through and let normal fetch/adapters attempt the original URL
    }
  }

  if (isXimalayaLink(link)) {
    const ximalayaRes = await resolveXimalayaLink(link, ctx.body["x-pt-local-id"])
    if (ximalayaRes) return { code: "0000", data: ximalayaRes }
    const hasKey = Boolean(process.env.XIMALAYA_APP_KEY && process.env.XIMALAYA_APP_SECRET)
    return {
      code: "E4004",
      showMsg: hasKey
        ? "喜马拉雅链接解析失败，该声音可能是付费内容或未开放输出。"
        : "当前服务器未配置喜马拉雅开放平台密钥，暂无法解析喜马拉雅链接，可改用小宇宙、Apple Podcast、RSS 或网易云播客链接。"
    }
  }

  if (isApplePodcastLink(link)) {
    const appleRes = await resolveApplePodcastLink(link)
    if (appleRes) return appleRes
  }

  const musicRes = await parseMusicLink(link)
  if (musicRes) return musicRes

  let fetched
  try {
    fetched = await safeFetchText(link, { timeoutMs: MAX_FETCH_MILLI })
  } catch (e) {
    if (e instanceof UnsafeUrlError) {
      return { code: "E4000", showMsg: e.message }
    }
    console.error("fetch url failed", e instanceof Error ? e.message : e)
    return {
      code: "E4004",
      showMsg: "目标网页请求超时或无法访问，请检查链接是否有效后重试。"
    }
  }

  if (fetched.status >= 400) {
    return {
      code: "E4004",
      showMsg: `无法访问该链接页面（HTTP ${fetched.status}），请确认链接可公开访问。`
    }
  }

  const finalUrl = fetched.finalUrl || link
  // If redirecting landed on a direct audio file or a supported music platform, dispatch again
  if (finalUrl !== link) {
    if (judgeIsCdnLink(finalUrl)) {
      return { code: "0000", data: buildDirectAudioContent(finalUrl) }
    }
    const redirectedMusic = await parseMusicLink(finalUrl)
    if (redirectedMusic) return redirectedMusic
    if (isApplePodcastLink(finalUrl)) {
      const appleRes = await resolveApplePodcastLink(finalUrl)
      if (appleRes) return appleRes
    }
  }

  if (fetched.contentType.toLowerCase().startsWith("audio/")) {
    return { code: "0000", data: buildDirectAudioContent(finalUrl) }
  }

  const body = fetched.data
  if (!body) {
    return { code: "E4004", showMsg: "目标页面返回内容为空，无法提取音频。" }
  }

  if (isRssOrAtomFeed(fetched.contentType, body)) {
    return parseRssFeed(body, finalUrl)
  }

  return parseHtml(body, finalUrl)
}

function checkParseTextRateLimit(ctx: RequestContext): RequestRes<ContentData> | null {
  const now = Date.now()
  parseTextGlobalHits = pruneHits(parseTextGlobalHits, now)
  if (parseTextGlobalHits.length >= PARSE_LIMIT_GLOBAL) {
    return { code: "E4290", showMsg: "操作太频繁，请稍后再试。" }
  }

  if (parseTextIpHits.size > 500) {
    for (const [k, hits] of parseTextIpHits) {
      const kept = pruneHits(hits, now)
      if (kept.length) parseTextIpHits.set(k, kept)
      else parseTextIpHits.delete(k)
    }
  }

  const ip = getClientIp(ctx)
  const ipHits = pruneHits(parseTextIpHits.get(ip) || [], now)
  if (ipHits.length >= PARSE_LIMIT_PER_IP) {
    parseTextIpHits.set(ip, ipHits)
    return { code: "E4290", showMsg: "操作太频繁，请稍后再试。" }
  }

  ipHits.push(now)
  parseTextGlobalHits.push(now)
  parseTextIpHits.set(ip, ipHits)
  return null
}

function pruneHits(hits: number[], now: number): number[] {
  return hits.filter(stamp => now - stamp < PARSE_LIMIT_WINDOW_MS)
}

function getClientIp(ctx: RequestContext): string {
  const forwarded = ctx.headers["x-forwarded-for"]
  const realIp = ctx.headers["x-real-ip"]
  const raw = Array.isArray(forwarded) ? forwarded[0] : forwarded || realIp || ctx.ip || "unknown"
  return String(Array.isArray(raw) ? raw[0] : raw).split(",")[0].trim() || "unknown"
}

export function judgeIsCdnLink(link: string): boolean {
  try {
    const url = new URL(link)
    return /\.(mp3|m4a|aac|wav|ogg|flac|opus)$/i.test(url.pathname)
  } catch {
    return false
  }
}

function buildDirectAudioContent(link: string): ContentData {
  let title = "直链音频"
  try {
    const parsed = new URL(link)
    const segment = decodeURIComponent(parsed.pathname.split("/").filter(Boolean).pop() || "")
    const clean = segment.replace(/\.(mp3|m4a|aac|wav|ogg|flac|opus)$/i, "").trim()
    if (clean) title = clean
  } catch {}
  return {
    infoType: "podcast",
    audioUrl: link,
    sourceType: "direct_audio",
    title,
    linkUrl: link,
    seriesName: "直链音频"
  }
}

function checkEntry(ctx: RequestContext): RequestRes<ContentData> | null {
  if (ctx.method !== "POST") return { code: "E4005", showMsg: "不支持的请求方式。" }
  const { link } = ctx.body || {}
  const clientId = ctx.body?.["x-pt-local-id"]
  if (!link || typeof link !== "string") return { code: "E4000", showMsg: "请粘贴有效的内容链接。" }
  if (!clientId) return { code: "E4000", showMsg: "缺少客户端标识，请刷新页面后重试。" }
  return null
}

function isApplePodcastLink(link: string): boolean {
  try {
    const host = new URL(link).hostname.toLowerCase()
    return host === "podcasts.apple.com" || host === "itunes.apple.com"
  } catch {
    return false
  }
}

async function resolveApplePodcastLink(link: string): Promise<RequestRes<ContentData> | null> {
  try {
    const parsed = new URL(link)
    const idMatch = parsed.pathname.match(/\/id(\d+)/i)
    const podcastId = idMatch?.[1] || ""
    const episodeId = parsed.searchParams.get("i") || ""
    if (!podcastId) return null

    const lookupUrl = `https://itunes.apple.com/lookup?id=${encodeURIComponent(podcastId)}&entity=podcastEpisode&limit=50`
    const lookupRes = await safeFetchText(lookupUrl, { timeoutMs: MAX_FETCH_MILLI })
    if (lookupRes.status >= 400 || !lookupRes.data) return null

    const json = parseJson(lookupRes.data)
    const results: any[] = Array.isArray(json?.results) ? json.results : []
    const collection = results.find(item => item?.wrapperType === "track" && item?.kind === "podcast") || results[0]
    const episodes = results.filter(item => item?.wrapperType === "podcastEpisode" && item?.episodeUrl)

    let targetEp = episodeId
      ? episodes.find(ep => String(ep.trackId) === episodeId)
      : episodes[0]

    if (targetEp?.episodeUrl) {
      const seriesName = String(collection?.collectionName || targetEp.collectionName || "Apple Podcast").trim()
      const imageUrl = targetEp.artworkUrl600 || collection?.artworkUrl600 || collection?.artworkUrl100 || ""
      const queueItems: QueueItem[] = (episodeId ? [targetEp] : episodes.slice(0, MAX_RSS_QUEUE_ITEMS)).map((ep: any, idx: number) => ({
        id: `apple_podcast:${ep.trackId || idx}`,
        sourceType: "apple_podcast",
        title: String(ep.trackName || "Apple Podcast 单集").trim(),
        artist: seriesName,
        imageUrl: ep.artworkUrl600 || imageUrl,
        linkUrl: ep.trackViewUrl || link,
        audioUrl: String(ep.episodeUrl)
      }))
      const first = queueItems[0]
      return {
        code: "0000",
        data: {
          infoType: "podcast",
          audioUrl: first.audioUrl || String(targetEp.episodeUrl),
          sourceType: "apple_podcast",
          title: first.title,
          description: stripHtml(targetEp.description || targetEp.shortDescription || ""),
          imageUrl,
          linkUrl: targetEp.trackViewUrl || link,
          seriesName,
          seriesUrl: collection?.collectionViewUrl || "",
          queue: {
            items: queueItems,
            currentIndex: 0,
            currentItemId: first.id,
            playMode: "sequence"
          }
        }
      }
    }

    const feedUrl = typeof collection?.feedUrl === "string" ? collection.feedUrl.trim() : ""
    if (feedUrl) {
      const feedFetched = await safeFetchText(feedUrl, { timeoutMs: MAX_FETCH_MILLI })
      if (feedFetched.status < 400 && feedFetched.data && isRssOrAtomFeed(feedFetched.contentType, feedFetched.data)) {
        return parseRssFeed(feedFetched.data, link, "apple_podcast")
      }
    }
  } catch (err) {
    console.error("apple podcast resolve failed", err instanceof Error ? err.message : err)
  }
  return null
}

function isRssOrAtomFeed(contentType: string, body: string): boolean {
  const ct = contentType.toLowerCase()
  if (ct.includes("xml") || ct.includes("rss") || ct.includes("atom")) return true
  const head = body.slice(0, 600).trim().toLowerCase()
  return head.startsWith("<?xml") || head.includes("<rss") || head.includes("<feed ") || head.includes("<feed>")
}

export function parseRssFeed(xml: string, originLink: string, sourceType = "rss_podcast"): RequestRes<ContentData> {
  const $ = cheerio.load(xml, { xmlMode: true })
  const channelTitle = cleanXmlText($("channel > title").first().text() || $("feed > title").first().text())
  const channelLink = cleanXmlText($("channel > link").first().text() || $("feed > link[rel='alternate']").attr("href") || "")
  const channelImage =
    $("channel > itunes\\:image").attr("href")
    || $("channel > image > url").first().text().trim()
    || $("feed > logo").first().text().trim()
    || ""

  const items: QueueItem[] = []
  let firstDescription = ""

  $("channel > item").each((idx, el) => {
    if (items.length >= MAX_RSS_QUEUE_ITEMS) return
    const item = $(el)
    const enclosure = item.find("enclosure").first()
    let audioUrl = (enclosure.attr("url") || "").trim()
    if (!audioUrl) {
      item.find("media\\:content, content").each((_, mediaEl) => {
        if (audioUrl) return
        const url = ($(mediaEl).attr("url") || "").trim()
        const type = ($(mediaEl).attr("type") || "").toLowerCase()
        if (url && (type.startsWith("audio/") || /\.(mp3|m4a|aac|wav|ogg|flac|opus)(\?|$)/i.test(url))) {
          audioUrl = url
        }
      })
    }
    if (!audioUrl || !/^https?:\/\//i.test(audioUrl)) return

    const title = cleanXmlText(item.find("title").first().text()) || `播客单集 ${idx + 1}`
    const guid = cleanXmlText(item.find("guid").first().text()) || String(idx)
    const epLink = cleanXmlText(item.find("link").first().text()) || originLink
    const epImage = item.find("itunes\\:image").attr("href") || channelImage
    const desc = stripHtml(item.find("description").first().text() || item.find("itunes\\:summary").first().text() || "")
    if (items.length === 0) firstDescription = desc

    items.push({
      id: `${sourceType}:${crypto.createHash("sha1").update(guid + "|" + audioUrl).digest("hex").slice(0, 16)}`,
      sourceType,
      title,
      artist: channelTitle || "播客 RSS",
      imageUrl: epImage || "",
      linkUrl: epLink,
      audioUrl
    })
  })

  if (!items.length) {
    return {
      code: "E4004",
      showMsg: "该 RSS 播客源中没有找到可播放的音频单集。"
    }
  }

  const first = items[0]
  const queue: RoomQueue = {
    items,
    currentIndex: 0,
    currentItemId: first.id,
    playMode: "sequence"
  }

  return {
    code: "0000",
    data: {
      infoType: "podcast",
      title: first.title,
      audioUrl: first.audioUrl || "",
      description: firstDescription,
      imageUrl: first.imageUrl || channelImage,
      linkUrl: first.linkUrl || originLink,
      sourceType,
      seriesName: channelTitle || "播客 RSS",
      seriesUrl: channelLink || originLink,
      queue
    }
  }
}

function cleanXmlText(value: string): string {
  return String(value || "").replace(/\s+/g, " ").trim()
}

function isXimalayaLink(link: string): boolean {
  try {
    const host = new URL(link).hostname.toLowerCase()
    return host === "xima.tv" || host.endsWith(".xima.tv") || host === "ximalaya.com" || host.endsWith(".ximalaya.com")
  } catch {
    return false
  }
}

async function resolveXimalayaLink(link: string, clientId?: string): Promise<ContentData | undefined> {
  if (!process.env.XIMALAYA_APP_KEY || !process.env.XIMALAYA_APP_SECRET) {
    return undefined
  }
  let fetched
  try {
    fetched = await safeFetchText(link, { timeoutMs: MAX_FETCH_MILLI })
  } catch {
    fetched = undefined
  }
  const finalUrl = fetched?.finalUrl || link
  const trackId = extractXimalayaTrackId(finalUrl) || extractXimalayaTrackId(link) || extractXimalayaTrackId(fetched?.data || "")
  if (!trackId) return undefined

  const [track, playInfo] = await Promise.all([
    requestXimalayaApi<XimalayaTrack>("/tracks/get_single", { track_id: trackId }, clientId),
    requestXimalayaApi<XimalayaPlayInfo[]>("/openapi_play_url/tracks/batch_get_play_info", { ids: trackId }, clientId)
  ])

  const audioUrl = pickXimalayaAudioUrl(playInfo?.[0])
  if (!audioUrl) return undefined

  const album = track?.subordinated_album
  return {
    infoType: "podcast",
    audioUrl,
    sourceType: "ximalaya",
    title: track?.track_title || `喜马拉雅声音 ${trackId}`,
    description: stripHtml(track?.track_intro || track?.track_rich_intro || ""),
    imageUrl: track?.cover_url_large || track?.cover_url_middle || track?.cover_url_small || album?.cover_url_large || album?.cover_url_middle || album?.cover_url_small || "",
    linkUrl: finalUrl,
    seriesName: album?.album_title || "",
    seriesUrl: album?.id ? `https://www.ximalaya.com/album/${album.id}` : ""
  }
}

function extractXimalayaTrackId(text: string): string {
  try {
    const url = new URL(text)
    if (url.hostname.includes("ximalaya.com")) {
      const lastNumericSegment = url.pathname.split("/").filter(Boolean).reverse().find(segment => /^\d+$/.test(segment))
      if (lastNumericSegment) return lastNumericSegment
      const srcId = url.searchParams.get("srcId") || url.searchParams.get("trackId") || url.searchParams.get("track_id")
      if (srcId && /^\d+$/.test(srcId)) return srcId
    }
  } catch {}

  const patterns = [
    /\/selfshare\/sound\/(\d+)/i,
    /\/sound\/(\d+)/i,
    /[?&](?:trackId|track_id|srcId)=([0-9]+)/i,
    /(["']trackId["']\s*:\s*|["']track_id["']\s*:\s*|["']srcId["']\s*:\s*["']?)(\d+)/i
  ]

  for (const pattern of patterns) {
    const match = text.match(pattern)
    if (!match) continue
    return match[2] || match[1] || ""
  }

  return ""
}

interface XimalayaAlbum {
  id?: number
  album_title?: string
  cover_url_small?: string
  cover_url_middle?: string
  cover_url_large?: string
}

interface XimalayaTrack {
  id?: number
  track_title?: string
  track_intro?: string
  track_rich_intro?: string
  cover_url_small?: string
  cover_url_middle?: string
  cover_url_large?: string
  subordinated_album?: XimalayaAlbum
}

interface XimalayaPlayInfo {
  play_url_64?: string
  play_url_64_m4a?: string
  play_url_24_m4a?: string
  play_url_32?: string
}

async function requestXimalayaApi<T>(
  path: string,
  businessParams: Record<string, string>,
  clientId?: string
): Promise<T | undefined> {
  const appKey = process.env.XIMALAYA_APP_KEY
  const appSecret = process.env.XIMALAYA_APP_SECRET
  if (!appKey || !appSecret) {
    return undefined
  }

  const params: Record<string, string> = {
    ...businessParams,
    app_key: appKey,
    client_os_type: process.env.XIMALAYA_CLIENT_OS_TYPE || "4",
    nonce: crypto.randomBytes(16).toString("hex"),
    timestamp: String(Date.now()),
    server_api_version: process.env.XIMALAYA_SERVER_API_VERSION || "1.0.0",
    device_id: process.env.XIMALAYA_DEVICE_ID || clientId || "podcast-together",
  }

  if (process.env.XIMALAYA_DEVICE_ID_TYPE) {
    params.device_id_type = process.env.XIMALAYA_DEVICE_ID_TYPE
  }

  params.sig = createXimalayaSig(params, appSecret)

  try {
    const res = await axios.get<T>(`${XIMALAYA_API_ORIGIN}${path}`, {
      timeout: MAX_FETCH_MILLI,
      params,
      headers: {
        "Content-Type": "application/x-www-form-urlencoded; charset=UTF-8",
        "X-Use-V2-Error-Code": "true"
      }
    })
    return res.data
  } catch (err) {
    console.error(`ximalaya api failed: ${path}`, err instanceof Error ? err.message : err)
    return undefined
  }
}

function createXimalayaSig(params: Record<string, string>, appSecret: string): string {
  const plain = Object.keys(params)
    .filter(key => key !== "sig")
    .sort()
    .map(key => `${key}=${params[key]}`)
    .join("&")

  if (process.env.XIMALAYA_SIG_MODE === "hmac_sha1_md5") {
    const hmac = crypto.createHmac("sha1", appSecret).update(plain, "utf8").digest()
    return crypto.createHash("md5").update(hmac).digest("hex")
  }

  return crypto.createHash("md5").update(`${appSecret}${plain}${appSecret}`, "utf8").digest("hex")
}

function pickXimalayaAudioUrl(playInfo?: XimalayaPlayInfo): string {
  if (!playInfo) return ""
  return playInfo.play_url_64_m4a || playInfo.play_url_64 || playInfo.play_url_24_m4a || playInfo.play_url_32 || ""
}

function stripHtml(input: string): string {
  if (!input) return ""
  return cheerio.load(input).text().replace(/\s+/g, " ").trim()
}

export function parseHtml(html: string, originLink: string): RequestRes<ContentData> {
  const $ = cheerio.load(html)

  // Xiaoyuzhou Next.js payload parser (handles both /episode/:id and /podcast/:id)
  if (/xiaoyuzhoufm\.com/i.test(originLink)) {
    const xyz = parseXiaoyuzhouNextData($, originLink)
    if (xyz) return { code: "0000", data: xyz }
  }

  let appName = ""
  let sourceType = ""
  let title = ""
  let audioUrl = ""
  let description = ""
  let imageUrl = ""
  let twitterImage = ""
  let linkUrl = ""
  let seriesName = ""
  let seriesUrl = ""
  const isMp = originLink.includes("mp.weixin.qq.com")

  $("head meta").each((_, el) => {
    const meta = $(el)
    const metaProperty = meta.attr("property")
    const metaName = meta.attr("name")
    const metaContent = meta.attr("content")

    if (metaProperty === "og:title") title = metaContent || ""
    else if (metaProperty === "og:description" || metaProperty === "description") description = metaContent || ""
    else if (metaProperty === "og:image") imageUrl = metaContent || ""
    else if (metaProperty === "og:audio" || metaProperty === "og:audio:secure_url") audioUrl = audioUrl || metaContent || ""
    else if (metaName === "application-name") appName = metaContent || ""
    else if (metaProperty === "twitter:image") twitterImage = metaContent || ""
    else if (metaProperty === "og:url") linkUrl = metaContent || ""
    else if (metaProperty === "og:site_name" && !appName) appName = metaContent || ""
  })

  // Extract JSON-LD PodcastEpisode / AudioObject metadata
  $("script[type='application/ld+json']").each((_, el) => {
    const ld = parseJson($(el).text())
    const nodes = Array.isArray(ld) ? ld : Array.isArray(ld?.["@graph"]) ? ld["@graph"] : [ld]
    for (const node of nodes) {
      if (!node || typeof node !== "object") continue
      const mediaUrl =
        node?.associatedMedia?.contentUrl
        || node?.audio?.contentUrl
        || (typeof node?.contentUrl === "string" && /\.(mp3|m4a|aac|wav|ogg|flac|opus)(\?|$)/i.test(node.contentUrl) ? node.contentUrl : "")
      if (!audioUrl && typeof mediaUrl === "string" && /^https?:\/\//i.test(mediaUrl)) {
        audioUrl = mediaUrl
      }
      if (!title && typeof node?.name === "string") title = node.name
      if (!description && typeof node?.description === "string") description = stripHtml(node.description)
      if (!imageUrl) {
        const img = typeof node?.image === "string" ? node.image : node?.image?.url
        if (typeof img === "string") imageUrl = img
      }
      if (!seriesName && typeof node?.partOfSeries?.name === "string") {
        seriesName = node.partOfSeries.name
      }
      if (!seriesUrl && typeof node?.partOfSeries?.url === "string") {
        seriesUrl = node.partOfSeries.url
      }
    }
  })

  if (!audioUrl) {
    const htmlAudioSrc = $("audio[src]").first().attr("src") || $("audio source[src]").first().attr("src") || ""
    if (htmlAudioSrc && /^https?:\/\//i.test(htmlAudioSrc)) {
      audioUrl = htmlAudioSrc
    }
  }

  if (!audioUrl) {
    audioUrl = getAudioUrl(html, { isMp })
  }

  if (!imageUrl && twitterImage) imageUrl = twitterImage
  if (!title) title = $("head title").text().trim() || ""

  $("head script").each((_, el) => {
    const script = $(el)
    const scriptName = script.attr("name")
    if (scriptName === "schema:podcast-show") {
      const scriptJson = parseJson(script.text())
      const epUrl = scriptJson?.url || ""
      if (epUrl) linkUrl = epUrl
      const partOfSeries = scriptJson?.partOfSeries || {}
      seriesName = partOfSeries.name || seriesName
      seriesUrl = partOfSeries.url || seriesUrl
      if (scriptJson?.description) description = scriptJson.description
    } else if (scriptName === "schema:podcast-episode") {
      const scriptJson = parseJson(script.text())
      if (scriptJson?.name) title = scriptJson.name
      if (scriptJson?.description) description = scriptJson.description
      if (scriptJson?.isPartOf) seriesName = scriptJson.isPartOf
    }
  })

  if (originLink.includes("pod.link")) {
    const forPodLink = handleForPodLink($, html)
    if (forPodLink.title) title = forPodLink.title
    if (forPodLink.description) description = forPodLink.description
    if (forPodLink.seriesName) seriesName = forPodLink.seriesName
    if (forPodLink.seriesUrl) seriesUrl = forPodLink.seriesUrl
    if (forPodLink.audioUrl) audioUrl = forPodLink.audioUrl
  }

  const isYzyx = originLink.includes("youzhiyouxing.cn")
  if (isYzyx) {
    const forYzyx = handleForYouZhiYouXing($)
    if (!imageUrl && forYzyx.imageUrl) imageUrl = forYzyx.imageUrl
    if (!seriesName && forYzyx.seriesName) seriesName = forYzyx.seriesName
  }

  if (!audioUrl) {
    return {
      code: "E4004",
      showMsg: "未在该页面找到可公开播放的音频地址，请尝试单集详情页链接、RSS 播客源、直链音频或本地上传。"
    }
  }

  if (isMp) {
    sourceType = "weixin_mp"
    imageUrl = ""
    const reg4Mp = /(?<=class="profile_nickname">)\S+(?=<\/strong>)/g
    const matches4Mp = html.matchAll(reg4Mp)
    for (const match of matches4Mp) seriesName = match[0]
  }

  if (!linkUrl) linkUrl = originLink

  if (appName === "小宇宙" || /xiaoyuzhoufm\.com/i.test(linkUrl)) sourceType = "xiaoyuzhou"
  else if (appName === "一派·Podcast") {
    sourceType = "sspai"
    if (!seriesName) seriesName = "一派·Podcast"
    if (!seriesUrl) seriesUrl = "https://sspai.typlog.io/"
  } else if (isYzyx) sourceType = "youzhiyouxing"
  else if (linkUrl.includes("podcasts.apple.com")) sourceType = "apple_podcast"
  else if (appName && !seriesName) seriesName = appName

  return {
    code: "0000",
    data: {
      infoType: "podcast",
      title,
      audioUrl,
      description,
      imageUrl,
      linkUrl,
      sourceType,
      seriesName,
      seriesUrl
    }
  }
}

function parseXiaoyuzhouNextData($: CheerioAPI, originLink: string): ContentData | null {
  const nextDataRaw = $("script#__NEXT_DATA__").first().text()
  if (!nextDataRaw) return null
  const nextData = parseJson(nextDataRaw)
  const pageProps = nextData?.props?.pageProps
  if (!pageProps || typeof pageProps !== "object") return null

  const episode = pageProps.episode
  if (episode && typeof episode === "object") {
    const audioUrl =
      episode?.enclosure?.url
      || episode?.media?.source?.url
      || episode?.mediaKey
      || ""
    if (typeof audioUrl === "string" && /^https?:\/\//i.test(audioUrl)) {
      const podcast = episode.podcast || pageProps.podcast || {}
      const title = String(episode.title || "小宇宙播客").trim()
      const seriesName = String(podcast.title || "小宇宙").trim()
      const imageUrl = episode?.image?.picUrl || podcast?.image?.picUrl || ""
      const description = stripHtml(episode.shownotes || episode.description || "")
      const eid = String(episode.eid || episode.id || originLink)
      const item: QueueItem = {
        id: `xiaoyuzhou:${eid}`,
        sourceType: "xiaoyuzhou",
        title,
        artist: seriesName,
        imageUrl,
        linkUrl: originLink,
        audioUrl
      }
      return {
        infoType: "podcast",
        title,
        audioUrl,
        description,
        imageUrl,
        linkUrl: originLink,
        sourceType: "xiaoyuzhou",
        seriesName,
        seriesUrl: podcast?.pid ? `https://www.xiaoyuzhoufm.com/podcast/${podcast.pid}` : "",
        queue: {
          items: [item],
          currentIndex: 0,
          currentItemId: item.id,
          playMode: "sequence"
        }
      }
    }
  }

  const podcast = pageProps.podcast
  const episodes: any[] = Array.isArray(podcast?.episodes) ? podcast.episodes : []
  const queueItems: QueueItem[] = episodes
    .map((ep: any, idx: number) => {
      const url = ep?.enclosure?.url || ep?.media?.source?.url || ""
      if (typeof url !== "string" || !/^https?:\/\//i.test(url)) return null
      return {
        id: `xiaoyuzhou:${ep.eid || idx}`,
        sourceType: "xiaoyuzhou",
        title: String(ep.title || "小宇宙播客").trim(),
        artist: String(podcast?.title || "小宇宙").trim(),
        imageUrl: ep?.image?.picUrl || podcast?.image?.picUrl || "",
        linkUrl: ep?.eid ? `https://www.xiaoyuzhoufm.com/episode/${ep.eid}` : originLink,
        audioUrl: url
      } satisfies QueueItem
    })
    .filter(Boolean)
    .slice(0, MAX_RSS_QUEUE_ITEMS) as QueueItem[]

  if (queueItems.length > 0) {
    const first = queueItems[0]
    return {
      infoType: "podcast",
      title: first.title,
      audioUrl: first.audioUrl || "",
      description: stripHtml(podcast?.description || ""),
      imageUrl: first.imageUrl || podcast?.image?.picUrl || "",
      linkUrl: first.linkUrl || originLink,
      sourceType: "xiaoyuzhou",
      seriesName: String(podcast?.title || "小宇宙").trim(),
      seriesUrl: originLink,
      queue: {
        items: queueItems,
        currentIndex: 0,
        currentItemId: first.id,
        playMode: "sequence"
      }
    }
  }

  return null
}

function parseJson(text: string): any {
  try {
    return JSON.parse(text)
  } catch {
    return {}
  }
}

function handleForPodLink($: CheerioAPI, html: string) {
  let title = ""
  let description = ""
  let seriesName = ""
  let seriesUrl = ""
  let audioUrl = ""

  $(".aj.ff.gp .am.dq .am.ao").each((i, el) => {
    const elText = $(el).text()
    if (elText) {
      if (i < 1) title = elText
      else seriesName = elText
    }
  })

  $(".cx .ef.eg").each((_, el) => {
    const elText = $(el).text()
    if (elText) description = elText.trim()
  })

  if (title) {
    let newHtml = html
    const idx = newHtml.indexOf("window.__STATE__")
    if (idx > 0) {
      newHtml = newHtml.substring(idx)
      const idx2 = newHtml.indexOf(title)
      if (idx2 > 0) {
        newHtml = newHtml.substring(idx2)
        audioUrl = getAudioUrl(newHtml, { isMp: false })
      }
    }
  }

  return { title, description, seriesName, seriesUrl, audioUrl }
}

function handleForYouZhiYouXing($: CheerioAPI) {
  let imageUrl = ""
  let seriesName = ""
  $(".lazy-image-container img").each((_, el) => {
    const src = $(el).attr("data-src")
    if (src) imageUrl = src
  })
  $("body .tw-text-14.tw-leading-none").each((_, el) => {
    const elText = $(el).text()
    if (elText) seriesName = elText.trim()
  })
  return { imageUrl, seriesName }
}

function getAudioUrl(html: string, opt: { isMp: boolean }): string {
  const unescaped = html.replace(/\\\//g, "/")
  const reg0 = /https?:\/\/[^\s/"'\\]{2,80}\/[^\s"'\\]{2,400}\.(mp3|m4a|aac|wav|ogg|opus)\?[^\s"'\\]{3,400}/gi
  let matches = unescaped.matchAll(reg0)
  for (const match of matches) return match[0]

  const reg = /https?:\/\/[^\s/"'\\]{2,80}\/[^\s"'\\]{2,400}\.(mp3|m4a|aac|wav|ogg|opus)/gi
  matches = unescaped.matchAll(reg)
  for (const match of matches) return match[0]

  if (!opt.isMp) return ""

  const reg2 = /(?<="voice_id":")\w{10,50}(?=")/g
  matches = html.matchAll(reg2)
  for (const match of matches) return WX_AUDIO_URL + match[0]

  const reg3 = /(?<='voice_id':')\w{10,50}(?=')/g
  matches = html.matchAll(reg3)
  for (const match of matches) return WX_AUDIO_URL + match[0]

  return ""
}

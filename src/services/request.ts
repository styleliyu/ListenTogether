import type { RequestParam, RequestRes } from "../types"
import time from "../utils/time"
import ptUtil from "../utils/pt-util"
import { clearServerSession, ensureServerToken } from "./session"

let localId = ""

function getCommonParam(): RequestParam {
  if (!localId) localId = ptUtil.getUserData().nonce as string
  return {
    "x-pt-version": PT_ENV.version,
    "x-pt-client": PT_ENV.client,
    "x-pt-stamp": time.getTime(),
    "x-pt-language": navigator.language,
    "x-pt-local-id": localId,
  }
}

export async function request<T = Record<string, any>>(
  url: string,
  body: Record<string, any> = {},
  method = "POST",
): Promise<RequestRes<T>> {
  const token = await ensureServerToken()
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
  }
  if (token) headers.Authorization = `Bearer ${token}`

  const response = await fetch(url, {
    method,
    headers,
    body: JSON.stringify({ ...getCommonParam(), ...body }),
  })

  if (response.status === 401) {
    clearServerSession()
  }
  return await response.json() as RequestRes<T>
}

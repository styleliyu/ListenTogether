import { Router, type Request, type Response } from "express"
import { NeteaseAuthService, NeteaseAuthServiceError } from "./neteaseAuthService"

export type NeteaseAuthRouteService = Pick<
  NeteaseAuthService,
  "startQrLogin" | "pollQrLogin" | "getStatus" | "logout"
>

function readClientId(req: Request): string {
  const headerValue = req.get("x-pt-local-id")
  const bodyValue = typeof req.body?.["x-pt-local-id"] === "string"
    ? req.body["x-pt-local-id"]
    : typeof req.body?.clientId === "string"
      ? req.body.clientId
      : ""
  return headerValue || bodyValue
}

function sendError(res: Response, error: unknown): void {
  if (error instanceof NeteaseAuthServiceError) {
    res.status(error.httpStatus).json({ code: error.code, message: error.message })
    return
  }
  res.status(500).json({ code: "E5000", message: "网易云登录服务异常" })
}

export function createNeteaseAuthRouter(service: NeteaseAuthRouteService): Router {
  const router = Router()

  router.post("/qr/start", async (req, res) => {
    try {
      const status = await service.startQrLogin(readClientId(req))
      res.json({ code: "0000", data: status })
    } catch (error) {
      sendError(res, error)
    }
  })

  router.post("/qr/poll", async (req, res) => {
    try {
      const loginId = typeof req.body?.loginId === "string" ? req.body.loginId : ""
      const status = await service.pollQrLogin(readClientId(req), loginId)
      res.json({ code: "0000", data: status })
    } catch (error) {
      sendError(res, error)
    }
  })

  router.get("/status", async (req, res) => {
    try {
      const status = await service.getStatus(readClientId(req))
      res.json({ code: "0000", data: status })
    } catch (error) {
      sendError(res, error)
    }
  })

  router.post("/logout", async (req, res) => {
    try {
      const loggedOut = await service.logout(readClientId(req))
      res.json({ code: "0000", data: { loggedOut } })
    } catch (error) {
      sendError(res, error)
    }
  })

  return router
}

import { neteaseAuthRepo } from "../repositories"
import { NeteaseAuthService } from "./neteaseAuthService"
import { NeteaseOpenApiClient } from "./neteaseOpenApiClient"
import { neteaseOpenApiConfig } from "./neteaseOpenApiConfig"

export const neteaseAuthService = new NeteaseAuthService(
  neteaseOpenApiConfig,
  new NeteaseOpenApiClient(neteaseOpenApiConfig),
  neteaseAuthRepo
)

import { defineApiRoute } from '../../http/api'

// Never refused for an old app (§2.2): monitoring and deploy checks send no generation.
export default defineApiRoute({
  GET: () => ({ ok: true, version: String(useRuntimeConfig().relayVersion) }),
}, { ungated: true })

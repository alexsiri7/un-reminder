---
id: "013"
title: "Cloudflare Worker (LLM proxy)"
status: "done"
updated: 2026-09-15
---

## Why

Calling an LLM API directly from the app would expose the API key in the APK. A personal Cloudflare Worker acts as a private proxy, handles auth, enforces spend caps, and fans out parallel generation.

## What

Hono-based Cloudflare Worker with three routes: `GET /v1/health` (status and generation version), `POST /v1/generate/batch` (variant generation), `POST /v1/habit-fields` (description autofill). It also stores each token's uploaded trigger history (`POST /v1/history`) and serves it back to Claude sessions through a stateless MCP server (`POST /mcp`), each token reading only its own. Service-wide spend status is served to token holders on `GET /v1/status`. Auth via per-user bearer tokens stored as salted hashes in KV (req 019). Generation requests also carry a Play Integrity token, bound to a hash of the body and decoded with Google before any LLM call: app recognition and licensing are enforced, device integrity is logged only, and tokens minted as integrity-exempt (debug builds) skip the check. Daily and monthly spend caps tracked in KV per token, with a service-wide cap as the backstop (req 019). Deployed via Wrangler.

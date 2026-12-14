/**
 * MeshAid Gateway Synchronization & Telemetry Server
 * Ingests bundles uploaded by nodes that regain cellular / Wi-Fi internet,
 * validates cryptographic signatures, deduplicates, and broadcasts live feeds over WebSocket.
 */

import { createServer, IncomingMessage, ServerResponse } from 'node:http';
import { WebSocketServer, WebSocket } from 'ws';
import {
  decodeWirePacket,
  toPublicKeyObject,
  Priority
} from '@meshaid/protocol';
import type { MeshAidWirePacket } from '@meshaid/protocol';

const PORT = process.env.PORT ? parseInt(process.env.PORT, 10) : 3000;
export const MAX_SYNC_BODY_BYTES = 1024 * 1024; // 1 MB hard limit
export const MAX_SEEN_IDS = 10_000;
export const MAX_TELEMETRY_RECORDS = 5_000;

export interface MeshTelemetryRecord {
  messageId: string;
  priority: number;
  hopCount: number;
  timestamp: number;
  ttlSeconds?: number;
  lat: number | null;
  lng: number | null;
  payload: Record<string, unknown> | string;
  receivedAt: number;
}

// Bounded in-memory deduplication cache (messageId -> expiry epoch ms)
const seenMessageIds = new Set<string>();
const seenExpiries = new Map<string, number>();

// Bounded central repository for ingested valid emergency incidents & telemetry
const telemetryStore = new Map<string, MeshTelemetryRecord>();
const centralIncidents = new Map<string, Record<string, unknown>>();

// Configurable trusted public key allowlist (normalized 32-byte raw Ed25519 hex) for P0 EMERGENCY_AUTHORITY alerts
const trustedAuthorityKeys = new Set<string>();

function normalizeAuthorityKeyHex(key: string | Buffer): string {
  const keyObj = toPublicKeyObject(key);
  return keyObj.export({ type: 'spki', format: 'der' }).subarray(12).toString('hex');
}

export function loadTrustedAuthorityKeysFromEnv(): void {
  const raw = process.env.TRUSTED_AUTHORITY_KEYS;
  if (!raw) return;
  for (const entry of raw.split(',')) {
    const trimmed = entry.trim();
    if (!trimmed) continue;
    try {
      trustedAuthorityKeys.add(normalizeAuthorityKeyHex(trimmed));
    } catch {
      // Ignore malformed env entries rather than crashing startup
    }
  }
}

loadTrustedAuthorityKeysFromEnv();

export function addTrustedAuthorityKey(key: string | Buffer): string {
  const normalized = normalizeAuthorityKeyHex(key);
  trustedAuthorityKeys.add(normalized);
  return normalized;
}

export function clearTrustedAuthorityKeys(): void {
  trustedAuthorityKeys.clear();
}

export function getTrustedAuthorityKeys(): ReadonlySet<string> {
  return trustedAuthorityKeys;
}

function extractSignerPublicKeyHex(wirePacket: MeshAidWirePacket): string | null {
  const payload = wirePacket.payloadJson;
  if (!payload) return null;
  const candidate = payload.publicKey ?? payload.senderPublicKey ?? payload.pubKey;
  if (typeof candidate !== 'string' || !candidate.trim()) return null;
  try {
    return normalizeAuthorityKeyHex(candidate);
  } catch {
    return null;
  }
}

function pruneBoundedStores(nowMs: number = Date.now()): void {
  for (const [id, expiresAtMs] of seenExpiries.entries()) {
    if (nowMs >= expiresAtMs) {
      seenExpiries.delete(id);
      seenMessageIds.delete(id);
    }
  }

  for (const [id, rec] of telemetryStore.entries()) {
    const ttlMs = (rec.ttlSeconds ?? 0) * 1000;
    if (ttlMs > 0 && nowMs >= rec.timestamp * 1000 + ttlMs) {
      telemetryStore.delete(id);
      centralIncidents.delete(id);
    }
  }

  while (seenMessageIds.size >= MAX_SEEN_IDS) {
    const oldestId = seenMessageIds.values().next().value;
    if (oldestId === undefined) break;
    seenMessageIds.delete(oldestId);
    seenExpiries.delete(oldestId);
  }

  while (telemetryStore.size >= MAX_TELEMETRY_RECORDS) {
    let victimId: string | null = null;
    let lowestPriority = -1;
    let oldestTs = Infinity;
    for (const [id, rec] of telemetryStore.entries()) {
      if (rec.priority > lowestPriority || (rec.priority === lowestPriority && rec.timestamp < oldestTs)) {
        lowestPriority = rec.priority;
        oldestTs = rec.timestamp;
        victimId = id;
      }
    }
    if (!victimId) break;
    telemetryStore.delete(victimId);
    centralIncidents.delete(victimId);
  }
}

export function clearStores(): void {
  seenMessageIds.clear();
  seenExpiries.clear();
  telemetryStore.clear();
  centralIncidents.clear();
}

const server = createServer(async (req: IncomingMessage, res: ServerResponse) => {
  const url = new URL(req.url ?? '/', `http://${req.headers.host || 'localhost'}`);

  // CORS headers for responder dashboard
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
  res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');

  if (req.method === 'OPTIONS') {
    res.writeHead(204);
    res.end();
    return;
  }

  // Health check
  if (req.method === 'GET' && url.pathname === '/health') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ status: 'ok', service: 'meshaid-gateway', timestamp: Date.now() }));
    return;
  }

  // Legacy incidents endpoint for Responder Dashboard
  if (req.method === 'GET' && url.pathname === '/api/v1/incidents') {
    const list = Array.from(centralIncidents.values());
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ count: list.length, incidents: list }));
    return;
  }

  // GET /api/mesh/telemetry: Return all ingested valid emergency incidents sorted by priority (P0 -> P3) and timestamp
  if (req.method === 'GET' && url.pathname === '/api/mesh/telemetry') {
    const incidents = Array.from(telemetryStore.values()).sort((a, b) => {
      if (a.priority !== b.priority) {
        return a.priority - b.priority; // P0 -> P3
      }
      return b.timestamp - a.timestamp; // Most recent first for matching priority
    });

    res.writeHead(200, { 'Content-Type': 'application/json' });
    if (url.searchParams.get('format') === 'envelope' || url.searchParams.get('envelope') === 'true') {
      res.end(JSON.stringify({ count: incidents.length, incidents }));
    } else {
      res.end(JSON.stringify(incidents));
    }
    return;
  }

  // POST /api/mesh/sync: Ingestion pipeline for base64 wire packets (max 1 MB, per-packet processing)
  if (req.method === 'POST' && url.pathname === '/api/mesh/sync') {
    const chunks: Buffer[] = [];
    let bodyBytes = 0;
    let abortedTooLarge = false;

    req.on('data', (chunk: Buffer | string) => {
      if (abortedTooLarge) return;
      const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, 'utf8');
      bodyBytes += buf.length;
      if (bodyBytes > MAX_SYNC_BODY_BYTES) {
        abortedTooLarge = true;
        res.writeHead(413, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: `Request body exceeds maximum allowed size (${MAX_SYNC_BODY_BYTES} bytes)` }));
        req.destroy();
        return;
      }
      chunks.push(buf);
    });

    req.on('end', () => {
      if (abortedTooLarge) return;
      try {
        const body = Buffer.concat(chunks).toString('utf8');
        if (!body || !body.trim()) {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ error: 'Missing request body: expected { packets: string[] }' }));
          return;
        }

        let parsed: unknown;
        try {
          parsed = JSON.parse(body);
        } catch (err) {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(JSON.stringify({ error: 'Malformed JSON payload', details: String(err) }));
          return;
        }

        if (
          !parsed ||
          typeof parsed !== 'object' ||
          !('packets' in parsed) ||
          !Array.isArray((parsed as { packets: unknown }).packets)
        ) {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({ error: 'Invalid payload: "packets" must be an array of base64 wire strings' })
          );
          return;
        }

        const packetsArray = (parsed as { packets: unknown[] }).packets;
        const receivedAt = Date.now();
        pruneBoundedStores(receivedAt);

        let accepted = 0;
        let duplicates = 0;
        let rejected = 0;
        const errors: Array<{ index: number; error: string }> = [];

        // Per-packet verification, P0 authority gating, deduplication, and storage
        for (let i = 0; i < packetsArray.length; i++) {
          const packetStr = packetsArray[i];
          if (typeof packetStr !== 'string') {
            rejected++;
            errors.push({ index: i, error: `Packet at index ${i} is not a string` });
            continue;
          }

          let packetBuffer: Buffer;
          try {
            packetBuffer = Buffer.from(packetStr, 'base64');
            if (packetBuffer.length === 0 && packetStr.length > 0) {
              throw new Error('Decoded base64 buffer is empty');
            }
          } catch (err) {
            rejected++;
            errors.push({ index: i, error: `Invalid base64: ${String(err)}` });
            continue;
          }

          let wirePacket: MeshAidWirePacket;
          try {
            wirePacket = decodeWirePacket(packetBuffer, {
              requireSignature: true,
              currentTimeSeconds: Math.floor(receivedAt / 1000)
            });
          } catch (err) {
            rejected++;
            errors.push({ index: i, error: (err as Error).message });
            continue;
          }

          // Enforce TRUSTED_AUTHORITY_KEYS allowlist for P0 (EMERGENCY_AUTHORITY) frames
          if (wirePacket.priority === Priority.EMERGENCY_AUTHORITY) {
            const signerHex = extractSignerPublicKeyHex(wirePacket);
            if (!signerHex || !trustedAuthorityKeys.has(signerHex)) {
              rejected++;
              errors.push({
                index: i,
                error: 'P0 EMERGENCY_AUTHORITY rejected: signer public key is not in TRUSTED_AUTHORITY_KEYS'
              });
              continue;
            }
          }

          if (seenMessageIds.has(wirePacket.messageId)) {
            duplicates++;
            continue;
          }

          pruneBoundedStores(receivedAt);
          seenMessageIds.add(wirePacket.messageId);
          seenExpiries.set(
            wirePacket.messageId,
            (wirePacket.timestampSeconds + wirePacket.ttlSeconds) * 1000
          );

          const telemetry: MeshTelemetryRecord = {
            messageId: wirePacket.messageId,
            priority: wirePacket.priority,
            hopCount: wirePacket.hopCount,
            timestamp: wirePacket.timestampSeconds,
            ttlSeconds: wirePacket.ttlSeconds,
            lat: wirePacket.latitude,
            lng: wirePacket.longitude,
            payload: wirePacket.payloadJson ?? wirePacket.payload.toString('utf8'),
            receivedAt
          };

          telemetryStore.set(wirePacket.messageId, telemetry);
          centralIncidents.set(wirePacket.messageId, {
            ...telemetry,
            id: wirePacket.messageId,
            ingestedAt: receivedAt
          });

          broadcastIncident(telemetry);
          accepted++;
        }

        if (packetsArray.length > 0 && accepted === 0 && duplicates === 0 && rejected > 0) {
          res.writeHead(400, { 'Content-Type': 'application/json' });
          res.end(
            JSON.stringify({
              error: 'Corrupted, expired, or tampered packet rejected',
              details: errors[0]?.error,
              accepted,
              ingested: accepted,
              duplicates,
              rejected,
              errors,
              totalIncidents: telemetryStore.size
            })
          );
          return;
        }

        res.writeHead(200, { 'Content-Type': 'application/json' });
        res.end(
          JSON.stringify({
            status: 'ok',
            accepted,
            ingested: accepted,
            duplicates,
            rejected,
            errors,
            totalIncidents: telemetryStore.size
          })
        );
      } catch (err) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        res.end(JSON.stringify({ error: 'Ingestion pipeline error', details: String(err) }));
      }
    });
    return;
  }

  // Legacy unauthenticated ingest endpoint disabled
  if (req.method === 'POST' && url.pathname === '/api/v1/sync/ingest') {
    res.writeHead(410, { 'Content-Type': 'application/json' });
    res.end(
      JSON.stringify({
        error: 'Legacy unauthenticated ingest endpoint removed; use signed wire ingestion at POST /api/mesh/sync'
      })
    );
    return;
  }

  res.writeHead(404, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify({ error: 'Not Found' }));
});

// Attach WebSocket live feed server to the HTTP listener
const wss = new WebSocketServer({ server });

export function broadcastIncident(incident: MeshTelemetryRecord): void {
  const message = JSON.stringify({
    event: 'EVENT_NEW_INCIDENT',
    type: 'EVENT_NEW_INCIDENT',
    data: incident,
    incident
  });

  for (const client of wss.clients) {
    if (client.readyState === WebSocket.OPEN) {
      client.send(message);
    }
  }
}

wss.on('connection', (ws: WebSocket) => {
  // Connected client live feed established
});

const isTesting =
  process.env.NODE_ENV === 'test' ||
  process.argv.includes('--test') ||
  Boolean(process.env.NODE_TEST_CONTEXT);

if (!isTesting) {
  server.listen(PORT, () => {
    console.log(`[MeshAid Gateway] Listening on http://localhost:${PORT}`);
  });
}

export {
  server,
  wss,
  telemetryStore,
  seenMessageIds,
  centralIncidents
};

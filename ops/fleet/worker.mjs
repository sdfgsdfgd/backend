const heartbeatMs = 20_000;
// Four scheduled renewals fit before the host's three-second demotion margin.
const leaseMs = 90_000;
const addressTtlMs = 2 * heartbeatMs;
const ok = (data, status = 200) => Response.json(data, {status, headers: {"Cache-Control": "no-store"}});
const fail = (status, message) => { throw Object.assign(new Error(message), {status}); };
const idPattern = /^[a-f0-9-]{36}$/;
const tokenPattern = /^[a-f0-9]{64}$/;
const keyPattern = /^ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI[A-Za-z0-9+/]{43}$/;
const hostPattern = /^[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}$/;
const isIpv4 = ip => typeof ip === "string" && ip.split(".").length === 4 &&
    ip.split(".").every(n => /^\d{1,3}$/.test(n) && String(Number(n)) === n && Number(n) <= 255);
const secret = () => crypto.randomUUID().replaceAll("-", "") + crypto.randomUUID().replaceAll("-", "");
async function digest(value) {
    const bytes = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
    return Array.from(new Uint8Array(bytes), n => n.toString(16).padStart(2, "0")).join("");
}

function snapshot(state, now) {
    const nodes = Object.values(state.nodes).map(n => ({
        id: n.id, name: n.name, ipv4: n.ipv4, primary: state.owner === n.id && now < state.expires,
        online: now - n.seen < leaseMs, last_seen_ms: n.seen,
        ip_since_ms: n.since, ip_changed: n.changed,
        ipv4_until_ms: Math.min(n.seen + addressTtlMs, (n.seen4 ?? n.seen) + 3 * heartbeatMs),
        ...(n.ipv6 && {ipv6:n.ipv6, ipv6_until_ms:Math.min(n.seen + addressTtlMs, n.seen6 + 3 * heartbeatMs)}),
    })).sort((a,b) => a.name.localeCompare(b.name) || a.id.localeCompare(b.id));
    return {observed_at_ms: now, primary_until_ms:state.expires, nodes, home_node_id:state.home ?? null};
}

export class Fleet {
    constructor(ctx, env) { this.ctx = ctx; this.env = env; }

    async fetch(request) {
        try {
            if (request.method === "GET" && new URL(request.url).pathname === "/__fleet/primary") {
                const state=await this.ctx.storage.get("fleet");
                const remaining=Math.max(0,(state?.expires || 0)-Date.now());
                return ok({id:remaining ? state.owner : null,term:state?.term || 0,remaining_ms:remaining});
            }
            if (request.method !== "POST") fail(405, "POST required");
            const action = new URL(request.url).pathname.split("/").pop();
            const raw = await request.text();
            if (raw.length > 8192) fail(413, "request too large");
            let body;
            try { body = JSON.parse(raw); } catch { fail(400, "invalid JSON"); }
            if (!body || typeof body !== "object" || Array.isArray(body)) fail(400, "invalid request");
            const supplied = request.headers.get("Authorization")?.match(/^Bearer ([a-f0-9]{64})$/)?.[1];
            if (!supplied) fail(401, "authentication required");
            const auth = await digest(supplied);
            const admin = !!this.env.FLEET_ADMIN && auth === await digest(this.env.FLEET_ADMIN);
            const ip = request.headers.get("CF-Connecting-IP");
            return await this.ctx.blockConcurrencyWhile(async () => {
                // Keep expected client errors inside the concurrency gate; a thrown callback resets a Durable Object.
                try { return await this.apply(action, body, auth, admin, ip); }
                catch (error) { return ok({error: error.status ? error.message : "fleet operation failed"}, error.status || 500); }
            });
        } catch (error) { return ok({error: error.status ? error.message : "fleet operation failed"}, error.status || 500); }
    }

    async apply(action, b, auth, admin, ip) {
        const now = Date.now();
        const state = await this.ctx.storage.get("fleet") || {nodes:{}, tickets:{}, owner:null, expires:0, term:0};
        for (const [key,ticket] of Object.entries(state.tickets)) if (ticket.until <= now) delete state.tickets[key];
        const save = () => this.ctx.storage.put("fleet", state);
        if (action === "ticket") {
            if (!admin) fail(403, "operator required");
            if (!idPattern.test(b.id) || typeof b.name !== "string" || !/^[\p{L}\p{N}][\p{L}\p{N} ._-]{0,62}$/u.test(b.name) ||
                !keyPattern.test(b.login_key) || !keyPattern.test(b.host_key) || !hostPattern.test(b.ssh_host) ||
                !/^[a-z_][a-z0-9_-]{0,30}$/.test(b.ssh_user) || typeof b.eligible !== "boolean") fail(400, "invalid node identity");
            const ticket = secret();
            state.tickets[await digest(ticket)] = {id:b.id, name:b.name, ssh_host:b.ssh_host, ssh_user:b.ssh_user,
                login_key:b.login_key,host_key:b.host_key,eligible:b.eligible,until:now+900_000};
            await save();
            return ok({ticket});
        }
        if (action === "snapshot" && admin) return ok(snapshot(state, now));
        if (action === "set-home" && admin) {
            if (!idPattern.test(b.id) || !state.nodes[b.id]) fail(400, "enrolled home node required");
            state.home = b.id; await save(); return ok({home_node_id:b.id});
        }
        if (action === "remove" && admin) {
            if (state.owner === b.id && now < state.expires) fail(409, "stop the incumbent before removing it");
            if (state.lastOwner === b.id) state.lastOwner = null;
            if (state.home === b.id) delete state.home;
            delete state.nodes[b.id]; await save(); return ok({removed:true});
        }
        if (!idPattern.test(b.id)) fail(400, "invalid node id");
        let node = state.nodes[b.id];
        if (action === "join") {
            if (!isIpv4(ip) || !tokenPattern.test(b.token)) fail(400, "IPv4 and node credential required");
            const token = await digest(b.token), ticket = state.tickets[auth];
            if (node && node.auth === token && auth === token) return ok({joined:true});
            if (!ticket || ticket.id !== b.id) fail(403, "invalid or expired enrollment ticket");
            if (node && (node.auth !== token || node.host_key !== ticket.host_key || node.login_key !== ticket.login_key))
                fail(409, "node identity already enrolled");
            if (Object.values(state.nodes).some(n => n.id !== b.id && (n.host_key === ticket.host_key || n.login_key === ticket.login_key)))
                fail(409, "device key already enrolled");
            const {until, ...identity} = ticket;
            const rotated = !!node && node.ipv4 !== ip;
            state.nodes[b.id] = {...identity, auth:token, ipv4:ip, since:rotated ? now : (node?.since ?? now),
                changed:rotated || (node?.changed ?? false), seen:now, seen4:now};
            delete state.tickets[auth]; await save(); return ok({joined:true});
        }
        if (!node || node.auth !== auth) fail(403, "unknown node");
        if (action === "release") {
            if (state.lastOwner === b.id && state.term === b.term) {
                state.expires = 0; state.owner = state.lastOwner = null; await save();
            }
            return ok({released:true});
        }
        if (action !== "beat") fail(404, "unknown operation");
        // The edge supplies the address. A member can only attest the connection it actually used.
        if (isIpv4(ip)) {
            if (node.ipv4 !== ip) { node.ipv4 = ip; node.since = now; node.changed = true; }
            node.seen4 = now;
        } else if (typeof ip === "string" && ip.includes(":") && /^[a-f0-9:]+$/i.test(ip)) {
            node.seen4 ??= node.seen;
            node.ipv6 = ip; node.seen6 = now;
        } else fail(400, "edge IP required");
        node.seen = now;
        if (state.expires <= now) state.owner = null;
        // A planned withdrawal is reported only after the local public workloads have stopped.
        if (b.withdrawn === true && b.ready === false && state.lastOwner === b.id && b.checked_term === state.term) {
            state.expires = 0; state.owner = state.lastOwner = null;
        }
        const former = state.nodes[state.lastOwner];
        const confirmedDown = former && now - former.seen >= leaseMs &&
            b.checked_owner === former.id && b.checked_term === state.term;
        const mayClaim = !state.owner && b.claim === true && (!former || former.id === b.id || confirmedDown);
        if (node.eligible && b.ready === true && (state.owner === b.id || mayClaim)) {
            if (!state.owner) { state.term++; state.owner = b.id; state.lastOwner = b.id; }
            state.expires = now + leaseMs;
        }
        await save();
        const peers = Object.values(state.nodes).filter(n => n.id !== b.id).map(n => ({
            id:n.id,name:n.name,ssh_host:n.ssh_host,ssh_user:n.ssh_user,login_key:n.login_key,host_key:n.host_key}));
        return ok({snapshot:snapshot(state,now),peers,owner:state.owner,last_owner:state.lastOwner || null,
            term:state.term,heartbeat_ms:heartbeatMs,remaining_ms:Math.max(0,state.expires-now)});
    }
}

export default {
    fetch(request, env) {
        if (!new URL(request.url).pathname.startsWith("/__fleet/")) return ok({error:"unknown route"},404);
        return env.FLEET.get(env.FLEET.idFromName("members")).fetch(request);
    },
};

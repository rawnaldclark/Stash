// Tries a private session on a running share server: a new app and a released one join it, and each says what reached it.
//
//   node scripts/check-rooms.mjs https://stashfm.app             opens a room, tries it and ends it
//   node scripts/check-rooms.mjs http://127.0.0.1:8787 room.json  keeps the room, and comes back to it the next time:
//                                                                 how an update, or the way back, treats an open session
//
// Needs Node 22 or later (its own WebSocket). A room is all it makes: no station, no post, nothing on the air.
import { existsSync, readFileSync, writeFileSync } from "node:fs";

const [url, keep] = process.argv.slice(2);
if (!url) throw new Error("usage: node scripts/check-rooms.mjs <server> [room.json]");
const base = url.replace(/\/$/, "");
const wait = (ms) => new Promise((done) => setTimeout(done, ms));

async function join(code, hello) {
    const ws = new WebSocket(`${base.replace(/^http/, "ws")}/v1/rooms/${code}/ws${hello.resumeToken ? "?r=1" : ""}`);
    const got = [];
    ws.onmessage = (event) => got.push(JSON.parse(event.data));
    await new Promise((open, fail) => { ws.onopen = open; ws.onerror = () => fail(new Error("no connection")); });
    ws.send(JSON.stringify({ t: "hello", ...hello }));
    for (let i = 0; i < 50 && !got.some((m) => m.t === "welcome"); i++) await wait(100);
    const welcome = got.find((m) => m.t === "welcome");
    if (!welcome) throw new Error(`no welcome: ${JSON.stringify(got)}`);
    return { ws, got, welcome, send: (message) => ws.send(JSON.stringify(message)) };
}

let room = keep && existsSync(keep) ? JSON.parse(readFileSync(keep, "utf8")) : null;
if (!room) {
    const answer = await fetch(`${base}/v1/rooms`, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify({ hostName: "Check" }) });
    if (answer.status !== 201) throw new Error(`no room: ${answer.status} ${await answer.text()}`);
    room = await answer.json();
}
const app = await join(room.code, { name: "New app", v: 4, hostKey: room.hostKey, resumeToken: room.hostToken });
const released = await join(room.code, { name: "Released app", v: 3, resumeToken: room.guestToken });

/** What [message] from [who] made the room send each of them, of kind [t]. */
async function reached(who, message, t) {
    app.got.length = 0; released.got.length = 0;
    who.send(message);
    await wait(1200); // past the room's pace for reactions too
    const of = (one) => one.got.filter((m) => m.t === t).map((m) => m.emoji ?? m.phrase).join(" ") || "nothing";
    return `new app ${of(app)}, released app ${of(released)}`;
}
const session = [...app.got, ...released.got].some((m) => m.t === "session" || m.state?.session);
console.log(`the room speaks v${app.welcome.state.v}${room.hostToken ? ", and both came back to it" : ""}; a session frame, which it must never send: ${session ? "SENT" : "none"}`);
console.log("a face from the new app:       ", await reached(app, { t: "react", emoji: "k:bear" }, "reaction"));
console.log("an emoji from the released one:", await reached(released, { t: "react", emoji: "\u2764\uFE0F" }, "reaction"));
console.log("a phrase from the new app:     ", await reached(app, { t: "say", phrase: "tune" }, "said"));

if (keep) writeFileSync(keep, JSON.stringify({ ...room, hostToken: app.welcome.token, guestToken: released.welcome.token }));
else { app.send({ t: "end" }); await wait(500); }
process.exit(0);

import { execFileSync } from "node:child_process";
import { readFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { test as base, expect } from "@playwright/test";

const coreURL = (process.env.E2E_CORE_URL ?? "http://localhost:8080").replace(/\/$/, "");
const realtimeURL = (process.env.E2E_REALTIME_URL ?? "ws://localhost:8081").replace(/\/$/, "");
const interviewId = process.env.E2E_DEMO_INTERVIEW_ID ?? "";

// Seed accounts of core's local profile (docs/design/dev-seed.md). Their
// password is E2E_SEED_PASSWORD, or 1234 as in core's local profile.
const seedPassword = process.env.E2E_SEED_PASSWORD ?? "1234";
const interviewerEmail = "user2@moing.test";
const intervieweeEmail = "user1@moing.test";

const clientScript = await readFile(new URL("./page-client.js", import.meta.url), "utf8");

// psql runs query in the local compose stack's database.
const repoRoot = fileURLToPath(new URL("../../../../../../", import.meta.url));
const psql = (query) =>
  execFileSync("docker", ["compose", "exec", "-T", "postgres", "psql", "-U", "core", "-d", "core", "-qtAc", query], {
    cwd: repoRoot,
    encoding: "utf8",
  }).trim();

class Participant {
  constructor(email, page) {
    this.email = email;
    this.page = page;
    this.pid = "";
    this.createdReservationId = null;
  }

  // waitFor waits for a message of type whose payload passes match and
  // returns its payload. It fails on any *.error message or a closed socket.
  async waitFor(type, match = () => true) {
    let found;
    await expect.poll(async () => {
      const messages = await this.page.evaluate(() => window.e2e.messages);
      const failure = messages.find((m) => m.type.endsWith(".error") || m.type === "ws.close");
      if (failure) throw new Error(`${this.email}: ${JSON.stringify(failure)}`);
      found = messages.find((m) => m.type === type && match(m.payload));
      return found !== undefined;
    }, { message: `${this.email} waits for ${type}` }).toBe(true);
    return found.payload;
  }

  waitStage(stage) {
    return this.waitFor("interview.state", (p) => p.stage === stage);
  }

  bytesReceived(pid) {
    return this.page.evaluate((p) => window.e2e.bytesReceived(p), pid);
  }

  async waitHearing(pid, more = 0) {
    await expect.poll(() => this.bytesReceived(pid), { message: `${this.email} hears ${pid}` }).toBeGreaterThan(more);
  }

  send(type, payload) {
    return this.page.evaluate(([t, p]) => window.e2e.send(t, p), [type, payload]);
  }
}

const test = base.extend({
  // openParticipant opens an isolated context on the app origin. The fixture
  // serves a blank page with the client and forwards /api to core, as the
  // Vercel rewrite does.
  openParticipant: async ({ browser, baseURL }, use) => {
    const participants = [];
    await use(async (email, role, roomId = interviewId) => {
      const context = await browser.newContext({ permissions: ["microphone"] });
      await context.route(`${baseURL}/**`, async (route) => {
        const url = new URL(route.request().url());
        if (url.pathname.startsWith("/api/")) {
          await route.fulfill({ response: await route.fetch({ url: coreURL + url.pathname + url.search }) });
          return;
        }
        await route.fulfill({
          contentType: "text/html",
          body: `<!DOCTYPE html><title>e2e</title><script type="module">${clientScript}</script>`,
        });
      });
      const page = await context.newPage();
      await page.goto("/");
      await page.waitForFunction(() => window.e2e !== undefined);
      const p = new Participant(email, page);
      participants.push(p);

      await page.evaluate(([e, pw]) => window.e2e.login(e, pw), [email, seedPassword]);
      // Reuse a reservation made for a demo by hand; cancel only the one made here.
      const list = await page.evaluate(() => window.e2e.api("GET", "/api/v1/reservations?status=RESERVED"));
      const existing = list.items.find((r) => String(r.room.id) === roomId);
      if (!existing) {
        const created = await page.evaluate(
          ([id, r]) => window.e2e.api("POST", "/api/v1/reservations", { roomId: Number(id), role: r }),
          [roomId, role],
        );
        p.createdReservationId = created.id;
      }
      return p;
    });

    for (const p of participants) {
      if (p.createdReservationId !== null) {
        await p.page.evaluate((id) => window.e2e.api("DELETE", `/api/v1/reservations/${id}`), p.createdReservationId);
      }
      await p.page.context().close();
    }
  },
});

test("시연방 면접 한 번: 이동, 대기실 분리, 시작, 질문, 재접속, 종료", async ({ openParticipant }) => {
  test.skip(interviewId === "", "E2E_DEMO_INTERVIEW_ID is not set");
  const question = "자기소개를 해 주세요";

  // realtime reads the participant list once, when the first participant
  // joins, so both reserve before either joins.
  const interviewer = await openParticipant(interviewerEmail, "INTERVIEWER");
  const interviewee = await openParticipant(intervieweeEmail, "INTERVIEWEE");
  const both = [[interviewer, interviewee], [interviewee, interviewer]];
  for (const p of [interviewer, interviewee]) {
    await p.page.evaluate(([url, id]) => window.e2e.connect(url, id), [realtimeURL, interviewId]);
    p.pid = (await p.waitFor("room.joined")).participantId;
    await p.waitStage("WAITING");
  }

  await interviewer.send("space.move", { x: 1.5, z: -2, yawRad: 1, pose: "STAND" });
  await interviewee.waitFor("space.moved", (m) => m.participantId === interviewer.pid);

  // The waiting room keeps the interviewee apart from the interviewer.
  for (const p of [interviewer, interviewee]) {
    await p.page.evaluate(() => window.e2e.joinVoice());
    await expect.poll(() => p.page.evaluate(() => window.e2e.voiceState())).toBe("connected");
  }
  await interviewer.page.waitForTimeout(1000);
  for (const [me, other] of both) {
    expect(await me.bytesReceived(other.pid), `${me.email} hears ${other.pid} while waiting`).toBe(0);
  }

  await interviewer.send("interview.advanceStage", { expectedStage: "WAITING" });
  await interviewee.waitStage("SEATING");
  for (const [me, other] of both) {
    await me.waitHearing(other.pid);
    test.info().annotations.push({
      type: "path",
      description: `${me.email}: ${await me.page.evaluate(() => window.e2e.selectedPath())}`,
    });
  }
  await interviewee.send("interview.sit");
  await interviewer.waitStage("INTERVIEWING");
  await interviewee.waitStage("INTERVIEWING");

  await interviewer.send("interview.askQuestion", { targetParticipantId: interviewee.pid, text: question });
  for (const p of [interviewer, interviewee]) {
    await p.waitFor("interview.state", (s) => s.currentQuestion?.text === question);
  }

  await interviewee.page.evaluate(() => window.e2e.disconnect());
  await interviewee.page.evaluate(([url, id]) => window.e2e.connect(url, id), [realtimeURL, interviewId]);
  expect((await interviewee.waitFor("room.joined")).participantId).toBe(interviewee.pid);
  await interviewee.waitFor("space.state");
  await interviewee.waitFor("interview.state", (s) => s.currentQuestion?.text === question);
  await interviewee.waitHearing(interviewer.pid, await interviewee.bytesReceived(interviewer.pid));

  await interviewer.send("interview.advanceStage", { expectedStage: "INTERVIEWING" });
  await interviewer.waitStage("FINISHED");
  await interviewee.waitStage("FINISHED");

  // Finishing stops the voice. Packets already on the way arrive first.
  await interviewer.page.waitForTimeout(300);
  for (const [me, other] of both) {
    const before = await me.bytesReceived(other.pid);
    await me.page.waitForTimeout(500);
    expect(await me.bytesReceived(other.pid), `${me.email} hears ${other.pid} after FINISHED`).toBe(before);
  }

  // Leaving empties the room, so realtime drops it and the next run starts
  // from WAITING again.
  await interviewer.send("room.leave");
  await interviewee.send("room.leave");
});

test("시연방이 아닌 방: 마이크 체크를 마치면 core에 출석이 남는다", async ({ openParticipant }) => {
  test.skip(process.env.E2E_LIFECYCLE === undefined, "E2E_LIFECYCLE is not set");
  // A room of its own that can still be reserved. It needs psql on the local
  // compose stack, as protocol/lifecycle_test.go does.
  const roomId = psql(
    "INSERT INTO interview_room (title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, " +
      "created_at, updated_at) VALUES ('[E2E]', 'PERSONALITY', now() + interval '3 hours', now() - interval '1 hour', " +
      "2, 2, now(), now()) RETURNING id",
  );
  const interviewer = await openParticipant(interviewerEmail, "INTERVIEWER", roomId);
  psql(`UPDATE interview_room SET starts_at = now(), capacity_checked_at = now() WHERE id = ${Number(roomId)}`);

  await interviewer.page.evaluate(([url, id]) => window.e2e.connect(url, id), [realtimeURL, roomId]);
  await interviewer.waitFor("room.joined");
  await interviewer.waitStage("WAITING");
  await interviewer.send("room.completeMicCheck");

  // The server sends no reply, so wait for core to have the record.
  await expect.poll(() => psql(`SELECT status FROM reservation WHERE room_id = ${Number(roomId)}`)).toBe("ATTENDED");
  // The fixture cannot cancel an attended reservation.
  interviewer.createdReservationId = null;
});

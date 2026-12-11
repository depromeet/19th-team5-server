import { readFile } from "node:fs/promises";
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
    await use(async (email, role) => {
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
      const existing = list.items.find((r) => String(r.room.id) === interviewId);
      if (!existing) {
        const created = await page.evaluate(
          ([id, r]) => window.e2e.api("POST", "/api/v1/reservations", { roomId: Number(id), role: r }),
          [interviewId, role],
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

test("시연방 면접 한 번: 입장, 시작, 착석, 서로 음성 수신, 종료", async ({ openParticipant }) => {
  test.skip(interviewId === "", "E2E_DEMO_INTERVIEW_ID is not set");

  // realtime reads the participant list once, when the first participant
  // joins, so both reserve before either joins.
  const interviewer = await openParticipant(interviewerEmail, "INTERVIEWER");
  const interviewee = await openParticipant(intervieweeEmail, "INTERVIEWEE");
  for (const p of [interviewer, interviewee]) {
    await p.page.evaluate(([url, id]) => window.e2e.connect(url, id), [realtimeURL, interviewId]);
    p.pid = (await p.waitFor("room.joined")).participantId;
    await p.waitStage("WAITING");
  }

  await interviewer.send("interview.advanceStage", { expectedStage: "WAITING" });
  await interviewee.waitStage("SEATING");
  await interviewee.send("interview.sit");
  await interviewer.waitStage("INTERVIEWING");
  await interviewee.waitStage("INTERVIEWING");

  for (const p of [interviewer, interviewee]) {
    await p.page.evaluate(() => window.e2e.joinVoice());
  }
  for (const [me, other] of [[interviewer, interviewee], [interviewee, interviewer]]) {
    await expect.poll(() => me.page.evaluate((pid) => window.e2e.bytesReceived(pid), other.pid), {
      message: `${me.email} hears ${other.pid}`,
    }).toBeGreaterThan(0);
    test.info().annotations.push({
      type: "path",
      description: `${me.email}: ${await me.page.evaluate(() => window.e2e.selectedPath())}`,
    });
  }

  await interviewer.send("interview.advanceStage", { expectedStage: "INTERVIEWING" });
  await interviewer.waitStage("FINISHED");
  await interviewee.waitStage("FINISHED");

  // Leaving empties the room, so realtime drops it and the next run starts
  // from WAITING again.
  await interviewer.send("room.leave");
  await interviewee.send("room.leave");
});

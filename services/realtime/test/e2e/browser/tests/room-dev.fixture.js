import { test as base, expect } from "@playwright/test";

export function parseRecvBytes(statsText) {
  const map = new Map();
  const re = /(p\d+):\s*(\d+)B\s*\(lost=(\d+)\)/g;
  let m;
  while ((m = re.exec(statsText || "")) !== null) {
    map.set(m[1], { bytes: Number(m[2]), lost: Number(m[3]) });
  }
  return map;
}

export class RoomDevPage {
  constructor(memberId, context, page) {
    this.memberId = memberId;
    this.context = context;
    this.page = page;
  }

  get connStatus() { return this.page.locator("#connStatus"); }
  get selectedPath() { return this.page.locator("#selectedPath"); }
  get statsSummary() { return this.page.locator("#statsSummary"); }
  get logBox() { return this.page.locator("#log"); }
  get muteButton() { return this.page.getByRole("button", { name: /^음소거:/ }); }

  async selectMember() {
    await this.page.getByLabel("회원 ID:").selectOption(this.memberId);
  }

  async clickJoinRoom() {
    await this.page.getByRole("button", { name: "방 입장" }).click();
  }

  async joinRoom() {
    await this.selectMember();
    await this.clickJoinRoom();
  }

  async leaveRoom() {
    await this.page.getByRole("button", { name: "방 퇴장" }).click();
  }

  async forceCloseWS() {
    await this.page.getByRole("button", { name: "WS 강제 끊기" }).click();
  }

  async reconnectWS() {
    await this.page.getByRole("button", { name: "WS 재연결" }).click();
  }

  async joinVoice() {
    await this.page.getByRole("button", { name: "음성 입장" }).click();
  }

  async toggleMute() {
    await this.muteButton.click();
  }

  async restartIce() {
    await this.page.getByRole("button", { name: "ICE 재시작" }).click();
  }

  async setHoldAnswer(checked) {
    const checkbox = this.page.getByLabel("answer 보류");
    if (checked) {
      await checkbox.check();
    } else {
      await checkbox.uncheck();
    }
  }

  async participants() {
    return this.page.evaluate(() => {
      const rows = Array.from(document.querySelectorAll("#participantsBody tr"));
      return rows
        .map((tr) => Array.from(tr.querySelectorAll("td")).map((td) => td.textContent.trim()))
        .filter((cells) => cells.length === 6)
        .map(([participantId, nickname, role, state, muted, speaking]) => ({
          participantId: participantId.replace(/\s*\(나\)$/, ""),
          isMe: participantId.includes("(나)"),
          nickname,
          role,
          state,
          muted,
          speaking,
        }));
    });
  }

  async participant(participantId) {
    return (await this.participants()).find((p) => p.participantId === participantId);
  }

  async recvBytes(participantId) {
    const text = await this.statsSummary.textContent();
    return parseRecvBytes(text).get(participantId)?.bytes ?? 0;
  }

  async logCount(pattern) {
    const text = await this.logBox.textContent();
    return ((text || "").match(pattern) || []).length;
  }
}

export const test = base.extend({
  room: async ({ browser }, use) => {
    /** @type {RoomDevPage[]} */
    const clients = [];

    const openClient = async (memberId, { initScript } = {}) => {
      // 각 클라이언트는 완전히 격리된 임시 컨텍스트(시크릿)에서 동작한다.
      const context = await browser.newContext({ permissions: ["microphone"] });
      const page = await context.newPage();
      if (initScript) {
        await page.addInitScript(initScript);
      }
      await page.goto("/");
      const client = new RoomDevPage(memberId, context, page);
      clients.push(client);
      return client;
    };

    const joinRoomAndVoice = async (memberIds) => {
      const joined = [];
      for (const id of memberIds) {
        const client = await openClient(id);
        await client.joinRoom();
        joined.push(client);
      }

      for (const c of joined) {
        await expect.poll(async () => {
          const list = await c.participants();
          return list.length === memberIds.length && list.every((p) => p.state === "CONNECTED");
        }).toBe(true);
      }

      for (const c of joined) {
        await c.joinVoice();
      }

      const peerCount = memberIds.length - 1;
      for (const c of joined) {
        await expect(c.connStatus).toContainText("PC: connected");
        await expect.poll(async () => {
          const map = parseRecvBytes(await c.statsSummary.textContent());
          return map.size === peerCount && Array.from(map.values()).every((v) => v.bytes > 0);
        }).toBe(true);
      }

      const list = await joined[0].participants();
      const pidByNickname = new Map(list.map((p) => [p.nickname, p.participantId]));
      return { joined, pidByNickname };
    };

    await use({ openClient, joinRoomAndVoice });

    for (const c of clients) {
      try {
        await c.leaveRoom();
      } catch {
        // 이미 닫힌 연결은 무시한다.
      }
      await c.context.close();
    }
  },
});

export { expect };

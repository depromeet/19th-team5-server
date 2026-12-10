import { test, expect, parseRecvBytes } from "./room-dev.fixture.js";

test.describe("realtime-dev 브라우저 음성 통화 E2E", () => {
  test("4인(면접관2·면접자2) 방 입장 및 음성 통화 성립", async ({ room }) => {
    const { joined } = await room.joinRoomAndVoice(["m1", "m2", "m3", "m4"]);

    await test.step("모든 참가자의 ICE 경로와 가짜 오디오 audioLevel 관측 확인", async () => {
      for (const c of joined) {
        await expect(c.selectedPath).toContainText("remote(host/udp/127.0.0.1:");
        await expect(c.logBox).not.toContainText("OFFER handling error");
      }

      await expect.poll(async () => {
        const list = await joined[0].participants();
        return list
          .filter((p) => !p.isMe)
          .some((p) => {
            const m = p.speaking.match(/\(([\d.]+)\)/);
            return m && Number(m[1]) > 0;
          });
      }).toBe(true);
    });
  });

  test("음소거 토글 시 상대 수신 중단 및 해제 복구", async ({ room }) => {
    const { joined, pidByNickname } = await room.joinRoomAndVoice(["m1", "m2"]);
    const [m1, m2] = joined;
    const p1 = pidByNickname.get("면접관1");

    await test.step("m1 음소거 ON -> m2에 MUTED 표시 및 수신 바이트 중단", async () => {
      await m1.toggleMute();
      await expect(m1.muteButton).toHaveText("음소거: ON");
      await expect.poll(async () => (await m2.participant(p1))?.muted).toBe("MUTED");

      // 1초 stats 주기 2회 이상 연속으로 바이트 변화가 없는지 확인한다.
      let prev = -1;
      await expect.poll(async () => {
        const curr = await m2.recvBytes(p1);
        const stopped = curr === prev;
        prev = curr;
        return stopped;
      }, { intervals: [1200, 1200, 1200] }).toBe(true);
    });

    await test.step("m1 음소거 OFF -> unmuted 복귀 및 수신 재개", async () => {
      const before = await m2.recvBytes(p1);
      await m1.toggleMute();
      await expect(m1.muteButton).toHaveText("음소거: OFF");
      await expect.poll(async () => (await m2.participant(p1))?.muted).toBe("unmuted");
      await expect.poll(() => m2.recvBytes(p1)).toBeGreaterThan(before);
    });
  });

  test("WS 강제 끊기 중 음성 유지 및 재연결 시 음소거 동기화", async ({ room }) => {
    const { joined, pidByNickname } = await room.joinRoomAndVoice(["m1", "m2"]);
    const [m1, m2] = joined;
    const p1 = pidByNickname.get("면접관1");
    const p2 = pidByNickname.get("면접관2");

    await test.step("m1 WS 강제 끊기 -> m2에 RECONNECTING 표시, 음성은 유지", async () => {
      await m1.forceCloseWS();
      await expect.poll(async () => (await m2.participant(p1))?.state).toBe("RECONNECTING");

      const before = await m2.recvBytes(p1);
      await expect.poll(() => m2.recvBytes(p1)).toBeGreaterThan(before);
    });

    await test.step("유예 중 m2 음소거 후 m1 WS 재연결 -> CONNECTED 복귀 및 MUTED 동기화", async () => {
      await m2.toggleMute();
      await m1.reconnectWS();

      await expect.poll(async () => {
        const me = await m1.participant(p1);
        const peer2 = await m1.participant(p2);
        return me?.state === "CONNECTED" && peer2?.muted === "MUTED";
      }).toBe(true);
      await expect(m1.logBox).not.toContainText("OFFER handling error");
    });
  });

  test("ICE 재시작 시 새 iceUfrag 협상 및 통화 유지", async ({ room }) => {
    const { joined, pidByNickname } = await room.joinRoomAndVoice(["m1", "m2"]);
    const [m1] = joined;
    const p2 = pidByNickname.get("면접관2");

    const beforeLog = await m1.logBox.textContent();
    const ufragsBefore = [...beforeLog.matchAll(/"iceUfrag":"([^"]+)"/g)].map((m) => m[1]);
    const lastUfragBefore = ufragsBefore.at(-1);

    await m1.restartIce();
    await expect.poll(async () => {
      const logText = await m1.logBox.textContent();
      const ufrags = [...logText.matchAll(/"iceUfrag":"([^"]+)"/g)].map((m) => m[1]);
      return ufrags.length > ufragsBefore.length && ufrags.at(-1) !== lastUfragBefore;
    }).toBe(true);

    const beforeBytes = await m1.recvBytes(p2);
    await expect.poll(() => m1.recvBytes(p2)).toBeGreaterThan(beforeBytes);
    await expect(m1.logBox).not.toContainText("OFFER handling error");
  });

  test("answer 보류 중 재연결 offer 수용 및 10초 answer-timeout", async ({ room }) => {
    const { joined } = await room.joinRoomAndVoice(["m1", "m2"]);
    const [m1, m2] = joined;

    await m1.setHoldAnswer(true);
    await m2.leaveRoom();
    await expect(m1.logBox).toContainText("ANSWER held");

    await test.step("have-remote-offer 상태에서 WS 재연결 시 재전송 offer 수용", async () => {
      const heldBefore = await m1.logCount(/ANSWER held/g);
      await m1.forceCloseWS();
      await m1.reconnectWS();

      await expect.poll(() => m1.logCount(/ANSWER held/g)).toBeGreaterThan(heldBefore);
      await expect(m1.logBox).not.toContainText("InvalidStateError");
    });

    await test.step("10초 경과 후 CONNECTION_FAILED(answer-timeout) 수신", async () => {
      await expect(m1.logBox).toContainText("CONNECTION_FAILED", { timeout: 15_000 });
      await expect(m1.logBox).toContainText("answer-timeout");
    });
  });

  test("같은 계정 새 탭 입장 시 4009 REPLACED 및 새 트랙 수신", async ({ room }) => {
    const { joined, pidByNickname } = await room.joinRoomAndVoice(["m1", "m2"]);
    const [m1Old, m2] = joined;
    const p1 = pidByNickname.get("면접관1");

    const attachPattern = new RegExp(`TRACK attached participantId=${p1}\\b`, "g");
    const attachBefore = await m2.logCount(attachPattern);
    const bytesBeforeReplace = await m2.recvBytes(p1);

    const m1New = await room.openClient("m1");
    await m1New.joinRoom();

    await expect(m1Old.logBox).toContainText("WS close code=4009");
    await expect(m1Old.logBox).toContainText("PC closed (4009 REPLACED)");

    await m1New.joinVoice();
    await expect(m1New.connStatus).toContainText("PC: connected");
    await expect.poll(() => m2.logCount(attachPattern)).toBeGreaterThan(attachBefore);

    // 새 receiver의 통계가 statsSummary에 반영된 뒤 바이트가 계속 증가하는지 확인한다.
    let firstAfterReplace = 0;
    await expect.poll(async () => {
      const curr = await m2.recvBytes(p1);
      if (curr > 0 && curr !== bytesBeforeReplace) {
        firstAfterReplace = curr;
        return true;
      }
      return false;
    }).toBe(true);
    await expect.poll(() => m2.recvBytes(p1)).toBeGreaterThan(firstAfterReplace);
  });

  test("4인 동시 방 입장 및 동시 음성 입장 경합 처리", async ({ room }) => {
    const memberIds = ["m1", "m2", "m3", "m4"];
    const opened = await Promise.all(memberIds.map((id) => room.openClient(id)));

    await test.step("4개 탭 동시 room.join", async () => {
      for (const c of opened) {
        await c.selectMember();
      }
      await Promise.all(opened.map((c) => c.clickJoinRoom()));

      for (const c of opened) {
        await expect.poll(async () => {
          const list = await c.participants();
          return list.length === 4 && list.every((p) => p.state === "CONNECTED");
        }).toBe(true);
      }
    });

    await test.step("4개 탭 동시 voice.join -> 에러 없이 모두 연결·수신", async () => {
      await Promise.all(opened.map((c) => c.joinVoice()));

      for (const c of opened) {
        await expect(c.connStatus).toContainText("PC: connected");
        await expect.poll(async () => {
          const map = parseRecvBytes(await c.statsSummary.textContent());
          return map.size === 3 && Array.from(map.values()).every((v) => v.bytes > 0);
        }).toBe(true);
        await expect(c.logBox).not.toContainText("OFFER handling error");
        await expect(c.logBox).not.toContainText("InvalidStateError");
      }
    });
  });

  test("음소거 중 완전 퇴장(room.leave) 후 재입장 시 같은 ID·음소거 해제·음성 복구", async ({ room }) => {
    const { joined, pidByNickname } = await room.joinRoomAndVoice(["m1", "m2"]);
    const [m1, m2] = joined;
    const p2 = pidByNickname.get("면접관2");

    await test.step("m2 음소거 ON 후 방 퇴장 -> m1 목록 제거 및 removetrack 확인", async () => {
      await m2.toggleMute();
      await expect.poll(async () => (await m1.participant(p2))?.muted).toBe("MUTED");

      await m2.leaveRoom();
      await expect(m2.logBox).toContainText("WS close code=1000");
      await expect.poll(async () => (await m1.participants()).length).toBe(1);
      await expect(m1.logBox).toContainText(`TRACK removed stream=${p2}`);
    });

    await test.step("m2 재입장·음성 입장 -> 같은 participantId·unmuted 상태 및 새 트랙 수신", async () => {
      const attachPattern = new RegExp(`TRACK attached participantId=${p2}\\b`, "g");
      const attachBefore = await m1.logCount(attachPattern);

      await m2.joinRoom();
      await expect(m2.connStatus).toContainText(`participantId: ${p2}`);
      await expect.poll(async () => {
        const target = await m1.participant(p2);
        return target?.state === "CONNECTED" && target?.muted === "unmuted";
      }).toBe(true);

      await m2.joinVoice();
      await expect(m2.connStatus).toContainText("PC: connected");
      await expect.poll(() => m1.logCount(attachPattern)).toBeGreaterThan(attachBefore);

      // 퇴장으로 제거되었던 receiver가 새로 붙어 0 -> >0 -> 계속 증가하는지 확인한다.
      await expect.poll(() => m1.recvBytes(p2)).toBeGreaterThan(0);
      const first = await m1.recvBytes(p2);
      await expect.poll(() => m1.recvBytes(p2)).toBeGreaterThan(first);
      await expect(m1.logBox).not.toContainText("OFFER handling error");
      await expect(m2.logBox).not.toContainText("OFFER handling error");
    });
  });

  test("UDP 후보 차단 시 ICE-TCP 경로로 연결·오디오 수신 및 ICE 재시작 유지", async ({ room }) => {
    // offer SDP의 UDP 후보와 송신 voice.candidate의 UDP 후보를 모두 차단해
    // prflx/udp 학습 우회 없이 ICE-TCP(host/tcp) 경로만 열려 있는 상태를 만든다.
    const blockUDPCandidates = () => {
      const origSetRemote = RTCPeerConnection.prototype.setRemoteDescription;
      RTCPeerConnection.prototype.setRemoteDescription = function (desc) {
        if (desc && desc.type === "offer" && typeof desc.sdp === "string") {
          const filtered = desc.sdp
            .split("\r\n")
            .filter((line) => !/^a=candidate:\S+\s+\d+\s+udp\s+/i.test(line))
            .join("\r\n");
          return origSetRemote.call(this, { type: desc.type, sdp: filtered });
        }
        return origSetRemote.call(this, desc);
      };

      const origSend = WebSocket.prototype.send;
      WebSocket.prototype.send = function (data) {
        if (typeof data === "string") {
          try {
            const msg = JSON.parse(data);
            if (
              msg.type === "voice.candidate" &&
              typeof msg.payload?.candidate === "string" &&
              /^candidate:\S+\s+\d+\s+udp\s+/i.test(msg.payload.candidate)
            ) {
              return;
            }
            if (msg.type === "voice.answer" && typeof msg.payload?.sdp === "string") {
              msg.payload.sdp = msg.payload.sdp
                .split("\r\n")
                .filter((line) => !/^a=candidate:\S+\s+\d+\s+udp\s+/i.test(line))
                .join("\r\n");
              return origSend.call(this, JSON.stringify(msg));
            }
          } catch {
            // JSON이 아닌 프레임은 그대로 보낸다.
          }
        }
        return origSend.call(this, data);
      };
    };

    const m1 = await room.openClient("m1", { initScript: blockUDPCandidates });
    const m2 = await room.openClient("m2", { initScript: blockUDPCandidates });
    await m1.joinRoom();
    await m2.joinRoom();

    for (const c of [m1, m2]) {
      await expect.poll(async () => {
        const list = await c.participants();
        return list.length === 2 && list.every((p) => p.state === "CONNECTED");
      }).toBe(true);
    }

    await m1.joinVoice();
    await m2.joinVoice();

    const list = await m1.participants();
    const p1 = list.find((p) => p.nickname === "면접관1")?.participantId;
    const p2 = list.find((p) => p.nickname === "면접관2")?.participantId;

    await test.step("양쪽 모두 remote(host/tcp/127.0.0.1:) 경로로 연결 및 양방향 오디오 수신", async () => {
      for (const c of [m1, m2]) {
        await expect(c.connStatus).toContainText("PC: connected");
        await expect(c.selectedPath).toContainText("remote(host/tcp/127.0.0.1:");
        await expect(c.logBox).not.toContainText("OFFER handling error");
      }
      await expect.poll(() => m1.recvBytes(p2)).toBeGreaterThan(0);
      await expect.poll(() => m2.recvBytes(p1)).toBeGreaterThan(0);
    });

    await test.step("TCP 경로에서 ICE 재시작 후에도 host/tcp 유지 및 오디오 지속 수신", async () => {
      const beforeLog = await m1.logBox.textContent();
      const ufragsBefore = [...beforeLog.matchAll(/"iceUfrag":"([^"]+)"/g)].map((m) => m[1]);
      const lastUfragBefore = ufragsBefore.at(-1);

      await m1.restartIce();
      await expect.poll(async () => {
        const logText = await m1.logBox.textContent();
        const ufrags = [...logText.matchAll(/"iceUfrag":"([^"]+)"/g)].map((m) => m[1]);
        return ufrags.length > ufragsBefore.length && ufrags.at(-1) !== lastUfragBefore;
      }).toBe(true);

      await expect(m1.selectedPath).toContainText("remote(host/tcp/127.0.0.1:");
      const beforeBytes = await m1.recvBytes(p2);
      await expect.poll(() => m1.recvBytes(p2)).toBeGreaterThan(beforeBytes);
      await expect(m1.logBox).not.toContainText("OFFER handling error");
    });
  });
});

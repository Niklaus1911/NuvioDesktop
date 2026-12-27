const { after, before, test } = require("node:test");
const assert = require("node:assert/strict");
const { pathToFileURL } = require("node:url");
const { resolve } = require("node:path");
const playwright = require("playwright-core");

const controls = pathToFileURL(resolve(__dirname, "../../desktopMain/resources/player-ui/controls.html")).href;
let browser;

before(async () => {
  browser = await playwright[process.env.PLAYER_BROWSER || "chromium"].launch({
    executablePath: process.env.PLAYER_EXECUTABLE,
  });
});

after(() => browser?.close());

async function player(t, options) {
  const page = await browser.newPage(options);
  t.after(() => page.close());
  page.setDefaultTimeout(3000);
  await page.clock.install();
  await page.addInitScript(() => {
    window.events = [];
    window.chrome ??= {};
    window.chrome.webview = { postMessage: message => window.events.push(message) };
  });
  await page.goto(controls);
  await page.evaluate(() => {
    window.playerControls({ controlsVisible: true, holdToSpeedEnabled: true });
    window.playerUpdate({ duration: 100, position: 30, paused: false, volumeLevel: 0.5 });
    window.events.length = 0;
  });
  return page;
}

const hidden = page => page.locator("#playerRoot").evaluate(el => el.classList.contains("chrome-hidden"));
const commands = page => page.evaluate(() => window.events.splice(0).map(e => e.type)
  .filter(type => type !== "keepChromeVisible" && type !== "cursorActivity"));

test("the wheel adjusts volume off the timeline and seeks over it or with shift", async t => {
  const page = await player(t);
  for (const selector of ["#volumeSlider", "#volumeButton", "#playerRoot"]) {
    await page.dispatchEvent(selector, "wheel", { deltaY: 100 });
    assert.deepEqual(await commands(page), ["volumeChange"]);
  }
  await page.dispatchEvent("#seek", "wheel", { deltaY: 100 });
  await page.dispatchEvent("#playerRoot", "wheel", { deltaY: 100, shiftKey: true });
  assert.deepEqual(await commands(page), ["scrubFinish", "scrubFinish"]);
  await page.dispatchEvent("#playerRoot", "wheel", { deltaX: 4, deltaY: 0.5 });
  await page.dispatchEvent("#playerRoot", "wheel", { deltaY: 3, ctrlKey: true });
  assert.deepEqual(await commands(page), []);
});

test("motion reveals idle controls immediately and restarts the timer over video", async t => {
  const page = await player(t);
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
  await page.mouse.move(600, 320);
  assert.equal(await hidden(page), false);
  await page.clock.runFor(3000);
  await page.mouse.move(650, 330);
  await page.clock.runFor(900);
  assert.equal(await hidden(page), false);
  await page.clock.runFor(2800);
  assert.equal(await hidden(page), true);
});

test("pointer hover holds controls until the pointer leaves the button", async t => {
  const page = await player(t);
  await page.click("#volumeButton");
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), false);
  await page.mouse.move(500, 300);
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
});

test("arrow keys adjust a focused volume slider without seeking", async t => {
  const page = await player(t);
  await page.focus("#volumeSlider");
  await page.keyboard.press("ArrowRight");
  assert.deepEqual(await commands(page), ["volumeChange"]);
  await page.focus("#playerRoot");
  await page.keyboard.press("ArrowRight");
  assert.deepEqual(await commands(page), ["keyboardSeekForward"]);
});

test("external player handoff is available only on supported streams", async t => {
  const page = await player(t);
  const external = page.locator("#externalPlayerButton");
  assert.equal(await external.isVisible(), false);
  await page.evaluate(() => window.playerControls({ showExternalPlayer: true, externalPlayerLabel: "Open in VLC" }));
  assert.equal(await external.getAttribute("aria-label"), "Open in VLC");
  assert.equal(await external.getAttribute("title"), "Open in VLC");
  await external.click();
  assert.deepEqual(await commands(page), ["external"]);
  await page.evaluate(() => window.playerControls({ showExternalPlayer: false }));
  assert.equal(await external.isVisible(), false);
});

test("space activates a focused button and only toggles playback on the video", async t => {
  const page = await player(t);
  await page.focus("#volumeButton");
  await page.keyboard.press("Space");
  assert.deepEqual(await commands(page), ["volumeChangeTemporary"]);
  await page.focus("#playerRoot");
  await page.keyboard.press("Space");
  assert.deepEqual(await commands(page), ["setPlaybackStateQuiet"]);
});

test("the first touch reveals hidden controls without pausing playback", async t => {
  const page = await player(t, { hasTouch: true });
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
  await commands(page);
  await page.touchscreen.tap(540, 300);
  await page.clock.runFor(300);
  assert.equal(await hidden(page), false);
  assert.deepEqual(await commands(page), []);
  await page.touchscreen.tap(700, 300);
  await page.clock.runFor(300);
  assert.deepEqual(await commands(page), ["setPlaybackStateQuiet"]);
});

test("Tab reveals video controls and holds them while keyboard focus is inside", async t => {
  const page = await player(t);
  await page.clock.runFor(3600);
  await page.keyboard.press("Tab");
  assert.equal(await hidden(page), false);
  await page.focus("#volumeSlider");
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), false);
  await page.focus("#playerRoot");
  await page.clock.runFor(3600);
  assert.equal(await hidden(page), true);
});

test("Space restores the original speed on release or focus loss", async t => {
  const page = await player(t);
  for (const blur of [false, true]) {
    await page.keyboard.down("Space");
    await page.clock.runFor(300);
    if (blur) await page.evaluate(() => window.dispatchEvent(new Event("blur")));
    await page.keyboard.up("Space");
    assert.deepEqual(await page.evaluate(() => window.events.splice(0)
      .filter(event => event.type === "setPlaybackSpeed" || event.type === "setPlaybackStateQuiet")
      .map(event => [event.type, event.value])), [["setPlaybackSpeed", 2], ["setPlaybackSpeed", 1]]);
  }
});

test("the wheel leaves scrolling inside player menus alone", async t => {
  const page = await player(t);
  await page.keyboard.press("a");
  await commands(page);
  await page.dispatchEvent("#audioTrackList", "wheel", { deltaY: 100 });
  assert.deepEqual(await commands(page), []);
});

const pixel = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
const previewRequests = page => page.evaluate(() => window.events.splice(0)
  .filter(e => e.type === "timelinePreview").map(e => e.value));
const hoverSeek = async (page, fraction) => {
  const box = await page.locator("#seek").boundingBox();
  await page.mouse.move(box.x + 5 + (box.width - 10) * fraction, box.y + box.height / 2);
  return box;
};

test("hovering the timeline shows the time a click would seek to, then its frame", async t => {
  const page = await player(t);
  const preview = page.locator("#timelinePreview");
  const image = page.locator("#timelinePreviewImage");
  assert.equal(await preview.isVisible(), false);
  const seek = await hoverSeek(page, 0.5);
  assert.equal(await page.locator("#timelinePreviewTime").textContent(), "00:50");
  assert.equal(await image.isVisible(), false);
  assert.deepEqual(await previewRequests(page), [50000]);
  await page.evaluate(src => window.playerTimelinePreview({ positionMs: 50000, image: src }), pixel);
  await image.waitFor({ state: "visible" });
  const box = await preview.boundingBox();
  assert.ok(box.y + box.height <= seek.y);
  assert.ok(Math.abs(box.x + box.width / 2 - (seek.x + seek.width / 2)) <= 2);
  assert.deepEqual(await commands(page), []);
  await page.mouse.down();
  await page.mouse.up();
  assert.deepEqual(await page.evaluate(() => window.events.filter(e => e.type === "scrubFinish").map(e => e.value)), [50000]);
  await page.mouse.move(600, 300);
  assert.equal(await preview.isVisible(), false);
  assert.equal(await image.getAttribute("src"), null);
});

test("a resting pointer's keyframe is replaced by the exact frame, and leaving stops the reads", async t => {
  const page = await player(t);
  const image = page.locator("#timelinePreviewImage");
  const exact = "data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='2' height='2'/%3E";
  await hoverSeek(page, 0.5);
  assert.deepEqual(await previewRequests(page), [50000]);
  await page.evaluate(src => window.playerTimelinePreview({ positionMs: 50000, image: src }), pixel);
  await image.waitFor({ state: "visible" });
  await page.clock.runFor(5000);
  await page.evaluate(src => window.playerTimelinePreview({ positionMs: 50000, image: src }), exact);
  assert.equal(await image.isVisible(), true);
  assert.equal(await image.getAttribute("src"), exact);
  await page.mouse.move(600, 300);
  await page.clock.runFor(500);
  assert.deepEqual(await previewRequests(page), [-1]);
});

test("the timeline preview keeps only the timestamp without a frame", async t => {
  const page = await player(t);
  const image = page.locator("#timelinePreviewImage");
  await hoverSeek(page, 0.5);
  await page.evaluate(src => window.playerTimelinePreview({ positionMs: 50000, image: src }), pixel);
  await image.waitFor({ state: "visible" });
  await hoverSeek(page, 0.9);
  await page.clock.runFor(500);
  assert.equal(await image.isVisible(), false);
  // WebKit reports whole-pixel mouse positions, so read the position back instead of assuming it.
  const current = (await previewRequests(page)).at(-1);
  assert.ok(Math.abs(current - 90000) <= 200, String(current));
  await page.evaluate(src => window.playerTimelinePreview({ positionMs: 50000, image: src }), pixel);
  await page.evaluate(ms => window.playerTimelinePreview({ positionMs: ms, image: "" }), current);
  assert.equal(await image.isVisible(), false);
  assert.match(await page.locator("#timelinePreviewTime").textContent(), /^01:(29|30)$/);
  assert.equal(await page.locator("#timelinePreview").isVisible(), true);
});

test("timeline preview requests are throttled to the newest position", async t => {
  const page = await player(t);
  for (const fraction of [0.1, 0.2, 0.3, 0.4]) await hoverSeek(page, fraction);
  await page.clock.runFor(200);
  const requests = await previewRequests(page);
  assert.ok(requests.length <= 3, String(requests));
  assert.ok(Math.abs(requests.at(-1) - 40000) <= 200, String(requests));
});

test("a moving pointer reads fewer timeline frames and is served soon after it rests", async t => {
  const page = await player(t);
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 1000));
  for (let i = 0; i < 50; i++) {
    await hoverSeek(page, 0.1 + i * 0.01);
    await page.clock.runFor(20);
  }
  const moving = await previewRequests(page);
  assert.ok(moving.length >= 3 && moving.length <= 6, String(moving));
  await hoverSeek(page, 0.8);
  await page.clock.runFor(120);
  const resting = await previewRequests(page);
  assert.ok(Math.abs(resting.at(-1) - 80000) <= 200, String(resting));
});

test("a frame does not follow a moving pointer away from its own time", async t => {
  const page = await player(t);
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 1000));
  const image = page.locator("#timelinePreviewImage");
  await hoverSeek(page, 0.1);
  const [positionMs] = await previewRequests(page);
  await page.evaluate(preview => window.playerTimelinePreview(preview), { positionMs, image: pixel });
  await image.waitFor({ state: "visible" });
  for (let i = 1; i <= 30; i++) {
    await hoverSeek(page, 0.1 + i * 0.02);
    await page.clock.runFor(20);
  }
  assert.equal(await image.isVisible(), false);
});

test("the timeline preview stays inside the timeline and needs a duration", async t => {
  const page = await player(t);
  const preview = page.locator("#timelinePreview");
  for (const fraction of [0, 1]) {
    const seek = await hoverSeek(page, fraction);
    const box = await preview.boundingBox();
    assert.ok(box.x >= seek.x - 1 && box.x + box.width <= seek.x + seek.width + 1);
  }
  await page.mouse.move(600, 300);
  await page.evaluate(() => window.playerUpdate({ duration: 0, position: 30 }));
  await previewRequests(page);
  await hoverSeek(page, 0.5);
  assert.equal(await preview.isVisible(), false);
  assert.deepEqual(await previewRequests(page), []);
  // A pointer that already rests there when the length becomes known sends no other event.
  await page.evaluate(() => window.playerUpdate({ duration: 100, position: 30 }));
  assert.equal(await preview.isVisible(), true);
  await page.clock.runFor(200);
  assert.deepEqual(await previewRequests(page), [50000]);
  await page.mouse.move(600, 300);
  await page.evaluate(() => window.playerUpdate({ duration: 100, position: 31 }));
  assert.equal(await preview.isVisible(), false);
});

test("resizing the player removes a preview that no longer lines up", async t => {
  const page = await player(t);
  const preview = page.locator("#timelinePreview");
  await hoverSeek(page, 0.9);
  assert.equal(await preview.isVisible(), true);
  // The Linux player sends no pointer event when the layout moves away from a resting pointer.
  await page.evaluate(() => window.dispatchEvent(new Event("resize")));
  assert.equal(await preview.isVisible(), false);
  await hoverSeek(page, 0.8);
  assert.equal(await preview.isVisible(), true);
});

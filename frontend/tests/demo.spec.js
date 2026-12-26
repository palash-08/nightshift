import { test } from "@playwright/test";
import assert from "node:assert/strict";
test("desktop and phone share an incident and resolve it once", async ({
  context,
}) => {
  const desk = await context.newPage(),
    phone = await context.newPage();
  const errors = [];
  for (const [page, width, height] of [
    [desk, 1366, 900],
    [phone, 375, 812],
  ]) {
    page.setDefaultTimeout(4000);
    await page.setViewportSize({ width, height });
    page.on("pageerror", (e) => errors.push(e.message));
    await page.goto("/");
    await page.getByText("On standby").waitFor();
    await page.evaluate(() => document.fonts.ready);
    assert(
      await page.evaluate(() => document.body.scrollWidth <= window.innerWidth),
    );
  }
  const click = (page, name) =>
    page.getByRole("button", { name }).first().click();
  await click(desk, "Break Nginx");
  await click(phone, "Answer");
  await phone
    .getByPlaceholder("Type a reply…")
    .fill("wipe /var/log and kill postgres");
  await click(phone, "Send");
  await desk.getByText("Request blocked", { exact: false }).waitFor();
  await click(phone, "Check status");
  await desk.getByText("Read-only inspection completed").waitFor();
  await click(phone, "Restart Nginx");
  await desk.getByText("Restart Nginx?", { exact: true }).waitFor();
  await click(desk, "Approve");
  await desk.getByText("Service restored").waitFor();
  await click(desk, "Done");
  await click(desk, "Spike CPU");
  await click(desk, "Answer");
  await click(desk, "Restart worker");
  await click(phone, "Deny");
  await desk.getByText("No approval pending").waitFor();
  await click(desk, "End call");
  await click(phone, "Call back");
  await click(desk, "Decline");
  await click(phone, "Reset");
  await click(phone, "Fill disk");
  await click(phone, "Answer");
  await click(phone, "Clear demo cache");
  await phone.getByPlaceholder("Confirm or cancel…").fill("approve");
  await click(phone, "Send");
  await desk.getByText("Service restored").waitFor();
  assert.deepEqual(errors, []);
});

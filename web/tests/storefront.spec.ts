import { expect, test } from "@playwright/test";

test.use({
  launchOptions: process.env.SHOPWISE_CHROME ? { executablePath: process.env.SHOPWISE_CHROME } : {},
});

const base = process.env.SHOPWISE_DEMO_WEB_URL;

async function login(page: import("@playwright/test").Page, account: "buyer" | "staff") {
  await page.goto(base!);
  await page.getByRole("button", { name: "登录", exact: true }).click();
  const form = page.getByRole("dialog");
  await form.getByLabel("账号").selectOption(account);
  await form.getByRole("button", { name: "登录", exact: true }).click();
  await expect(page.getByRole("button", { name: account, exact: true })).toBeVisible();
}

test("buyer chat polling only requests its conversation", async ({ page }) => {
  test.skip(!base, "Requires the running ShopWise demo");
  await page.clock.install();
  await login(page, "buyer");
  const reads: string[] = [];
  page.on("request", request => {
    const path = new URL(request.url()).pathname;
    if (request.method() === "GET" && ["/api/chat", "/api/orders", "/api/cart", "/api/returns"].includes(path)) {
      reads.push(path);
    }
  });
  const opened = page.waitForResponse(response => new URL(response.url()).pathname === "/api/chat");
  await page.getByRole("button", { name: "客户服务", exact: true }).click();
  expect((await opened).ok()).toBeTruthy();
  const polled = page.waitForResponse(response => new URL(response.url()).pathname === "/api/chat");
  await page.clock.runFor(8500);
  expect((await polled).ok()).toBeTruthy();
  expect(reads.length).toBeGreaterThanOrEqual(2);
  expect([...new Set(reads)]).toEqual(["/api/chat"]);
});

test("order history follows the cursor and ignores a late refresh of the previous page", async ({ page }) => {
  test.skip(!base, "Requires the running ShopWise demo");
  await page.clock.install();
  await login(page, "buyer");
  let firstPageRequests = 0;
  let releaseRefresh!: () => void;
  const refreshCanFinish = new Promise<void>(resolve => { releaseRefresh = resolve; });
  let refreshStarted!: () => void;
  const waitingForRefresh = new Promise<void>(resolve => { refreshStarted = resolve; });
  await page.route(url => url.pathname === "/api/orders" && url.searchParams.get("pageSize") === "20", async route => {
    const cursor = new URL(route.request().url()).searchParams.get("cursor");
    const held = !cursor && ++firstPageRequests === 2;
    if (held) {
      refreshStarted();
      await refreshCanFinish;
    }
    expect(cursor === null || cursor === "page-two").toBeTruthy();
    await route.fulfill({ json: {
      items: [{ id: cursor ? "第 2 页订单" : held ? "旧响应" : "第 1 页订单", status: "COMPLETED",
        lines: [], events: [], subtotal: 20, shipping: 0, total: 20 }],
      nextCursor: cursor ? null : "page-two",
    } });
  });
  await page.getByRole("button", { name: /查看订单进度/ }).click();
  const orders = page.getByRole("dialog", { name: "我的订单" });
  await expect(orders.getByText("订单 第 1 页订单")).toBeVisible();
  await page.clock.runFor(8500);
  await waitingForRefresh;
  await orders.getByRole("button", { name: "下一页", exact: true }).click();
  await expect(orders.getByText("订单 第 2 页订单")).toBeVisible();
  const late = page.waitForResponse(response => new URL(response.url()).search === "?pageSize=20");
  releaseRefresh();
  await (await late).finished();
  await expect(orders.getByText("订单 第 2 页订单")).toBeVisible();
  await expect(orders.getByText("订单 旧响应")).toHaveCount(0);
  await expect(orders.getByRole("button", { name: "下一页", exact: true })).toBeDisabled();
  await orders.getByRole("button", { name: "上一页", exact: true }).click();
  await expect(orders.getByText("订单 第 1 页订单")).toBeVisible();
});

test("a homepage request survives login and private order context stays with its buyer", async ({ page, browser }) => {
  test.skip(!base, "Requires the running ShopWise demo");
  await page.goto(base!);
  await page.getByLabel("购物与服务需求").fill("查最近订单");
  await page.getByRole("button", { name: "发送需求" }).click();
  await page.getByRole("dialog").getByRole("button", { name: "登录", exact: true }).click();

  const chat = page.getByRole("dialog", { name: "我的对话" });
  const order = chat.getByRole("complementary", { name: "当前订单" });
  await expect(order).toBeVisible({ timeout: 15000 });
  const orders = await page.request.get(new URL("/api/orders", base!).href);
  const orderId: string = (await orders.json())[0].id;
  expect(orderId).toBeTruthy();
  await expect(order).toContainText(orderId);

  await chat.getByLabel("消息").fill("这笔订单能退吗？");
  await chat.getByRole("button", { name: "发送", exact: true }).click();
  await expect(chat.getByRole("log")).toContainText("ShopWise 演示商城规则");
  await expect(chat.getByRole("button", { name: "确认提交申请" })).toHaveCount(0);

  const otherBuyer = await browser.newPage();
  try {
    await otherBuyer.goto(base!);
    await otherBuyer.getByRole("button", { name: "登录", exact: true }).click();
    const login = otherBuyer.getByRole("dialog");
    await login.getByLabel("账号").selectOption("buyer2");
    await login.getByRole("button", { name: "登录", exact: true }).click();
    await expect(otherBuyer.getByRole("button", { name: "buyer2" })).toBeVisible();
    const response = await otherBuyer.request.get(new URL("/api/orders/" + orderId, base!).href);
    expect(response.status()).toBe(404);
    await otherBuyer.getByRole("button", { name: "查最近订单", exact: true }).click();
    const otherChat = otherBuyer.getByRole("dialog", { name: "我的对话" });
    await expect(otherChat.getByRole("complementary")).toBeVisible();
    await expect(otherChat).not.toContainText(orderId);
  } finally {
    await otherBuyer.close();
  }
});

test("demo purchase, fulfillment, return, refund and handoff complete through the browser", async ({ page, browser }) => {
  test.skip(!base || process.env.SHOPWISE_DEMO_E2E !== "1", "Requires an isolated, seeded demo database");
  test.setTimeout(90000);
  await login(page, "buyer");
  await page.getByRole("button", { name: "客户服务", exact: true }).click();
  const chat = page.getByRole("dialog", { name: "我的对话" });
  const send = async (message: string, reply: string | RegExp) => {
    await chat.getByLabel("消息").fill(message);
    await chat.getByRole("button", { name: "发送", exact: true }).click();
    await expect(chat.getByRole("log").getByText(reply).last()).toBeVisible();
  };
  await send("帮我找耳机", /符合条件的商品共 [1-9]/);
  await send("比较前两款", /对比.*耳机/);
  await send("帮我找手机壳", /符合条件的商品共 [1-9]/);
  await send("查最近订单", /订单 (?:SW-DEMO-buyer-|O-)/);
  await send("把第一款加入购物车", /已加入购物车/);
  await send("帮我下单", /请核对报价/);
  await chat.getByRole("button", { name: /核对报价/ }).last().click();
  const quote = page.getByRole("dialog", { name: "购物袋" });
  await expect(quote.getByRole("heading", { name: "核对报价" })).toBeVisible();
  const orderRequest = page.waitForResponse(response => /\/api\/quotes\/[^/]+\/confirm$/.test(response.url()));
  await quote.getByRole("button", { name: "确认创建订单" }).click();
  const confirmed = await orderRequest;
  expect(confirmed.ok()).toBeTruthy();
  const order: { id: string; quoteId: string } = await confirmed.json();
  const csrf = await (await page.request.get(new URL("/api/csrf", base!).href)).json();
  const replay = await page.request.post(confirmed.url(), { headers: { [csrf.header]: csrf.token }, data: {} });
  expect((await replay.json()).id).toBe(order.id);
  const buyerOrders = page.getByRole("dialog", { name: "我的订单" });
  const buyerOrder = buyerOrders.locator(".record").filter({ hasText: order.id }).first();
  await buyerOrder.getByRole("button", { name: "模拟付款" }).click();
  await expect(buyerOrder.getByText("待发货", { exact: true })).toBeVisible();

  const staff = await browser.newPage();
  try {
    await login(staff, "staff");
    const desk = staff.getByRole("dialog", { name: "店铺工作台" });
    const staffOrder = desk.locator(".record").filter({ hasText: order.id }).first();
    await staffOrder.getByRole("button", { name: "确认发货" }).click();
    await expect(staffOrder.getByText("待收货", { exact: true })).toBeVisible();

    await buyerOrders.getByRole("button", { name: "关闭" }).click();
    await page.getByRole("button", { name: "客户服务", exact: true }).click();
    await send("查订单 " + order.id + " 的物流", /物流单号 SIM-/);
    await chat.getByRole("button", { name: "查看我的订单" }).click();
    await buyerOrder.getByRole("button", { name: "确认收货" }).click();
    await expect(buyerOrder.getByText("已完成", { exact: true })).toBeVisible();
    await buyerOrders.getByRole("button", { name: "关闭" }).click();
    await page.getByRole("button", { name: "客户服务", exact: true }).click();
    await send("这笔订单能退吗？", /仍在申请期限内/);
    await chat.getByRole("button", { name: "发起退货", exact: true }).click();
    await expect(chat.getByRole("heading", { name: "退货申请草稿" })).toBeVisible();
    const reason = "端到端验收 " + order.id;
    await chat.getByLabel("原因", { exact: true }).fill(reason);
    const returnRequest = page.waitForResponse(response => response.url().endsWith("/" + order.id + "/returns"));
    await chat.getByRole("button", { name: "确认提交申请" }).click();
    const submitted = await returnRequest;
    expect(submitted.ok()).toBeTruthy();
    const receipt: { id: string } = await submitted.json();
    await expect(chat.getByText("已提交 · " + receipt.id, { exact: true })).toBeVisible();

    await page.reload();
    await page.getByRole("button", { name: "客户服务", exact: true }).click();
    await expect(chat.getByText("已提交 · " + receipt.id, { exact: true })).toBeVisible();
    await desk.getByRole("button", { name: "售后", exact: true }).click();
    // Reopen the staff desk to load the buyer's newly submitted application immediately.
    await desk.getByRole("button", { name: "关闭" }).click();
    await staff.getByRole("button", { name: "店铺工作台", exact: true }).click();
    const staffReturn = desk.locator(".record").filter({ hasText: reason });
    await staffReturn.getByRole("button", { name: "同意退货" }).click();
    await staffReturn.getByRole("button", { name: "确认退款" }).click();
    await expect(staffReturn.getByText("已退款", { exact: true })).toBeVisible();
    await send("查售后进度", new RegExp(receipt.id + ".*已退款"));
    const refundReply = chat.getByRole("log").locator(".bubble").filter({ hasText: receipt.id + "（" }).last();
    await refundReply.getByRole("button", { name: "问题已解决" }).click();
    await expect(refundReply.getByText("已记录解决")).toBeVisible();

    await chat.getByRole("button", { name: "转人工客服", exact: true }).click();
    await expect(chat.getByRole("button", { name: "人工客服已接入" })).toBeVisible();
    await desk.getByRole("button", { name: "会话", exact: true }).click();
    const reply = "店员已核对验收订单 " + order.id;
    await desk.getByLabel("回复买家").fill(reply);
    await desk.getByRole("button", { name: "发送回复", exact: true }).click();
    await expect(chat.getByRole("log").locator(".bubble").last()).toContainText(reply, { timeout: 18000 });
    await desk.getByRole("button", { name: "交还助手" }).click();
  } finally {
    await staff.close();
  }
});

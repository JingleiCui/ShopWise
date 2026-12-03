import { expect, test } from "@playwright/test";

test.use({ launchOptions: process.env.SHOPWISE_CHROME ? { executablePath: process.env.SHOPWISE_CHROME } : {} });

test("compares local offers and scopes order history to the signed-in buyer", async ({ page }) => {
  const base = process.env.SHOPWISE_LOCAL_WEB_URL;
  test.skip(!base, "Requires an isolated instance with SHOPWISE_LOCAL_FIXTURES=true");
  await page.goto(base!);
  await expect(page.getByRole("heading", { name: "本地多店商城" })).toBeVisible();
  await page.getByLabel("关键词").fill("electronics-01-1");
  await expect(page.getByRole("button", { name: "搜索商品" })).toBeEnabled();
  await page.getByRole("button", { name: "搜索商品" }).click();
  await expect(page.getByRole("status")).toContainText("共 3 个规格");
  await page.getByRole("button", { name: "比较 无线耳机 基础款 青杉百货" }).click();
  await page.getByRole("button", { name: "比较 无线耳机 基础款 港湾精选" }).click();
  await expect(page.getByRole("table")).toContainText("青杉百货");
  await expect(page.getByRole("table")).toContainText("港湾精选");

  const signIn = async (buyer: string) => {
    await page.getByLabel("买家或店员账号").fill(buyer);
    await page.getByLabel("密码").fill("ShopWise123!");
    await page.getByRole("button", { name: "登录查看订单" }).click();
    await expect(page.getByRole("button", { name: `退出 ${buyer}`, exact: true })).toBeEnabled();
  };
  expect((await page.request.get(new URL("/api/v1/local/orders", base).href)).status()).toBe(401);
  await signIn("buyer");
  await page.getByRole("button", { name: /青杉百货 · #1001/ }).click();
  await expect(page.getByText(/LOCAL-CEDAR-1001-1/)).toBeVisible();
  await page.getByRole("button", { name: /港湾精选 · #1001/ }).click();
  await expect(page.getByText(/退货期限 15 天/)).toBeVisible();
  await expect(page.getByText("退款记录", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "退出 buyer", exact: true }).click();
  await signIn("buyer2");
  await expect(page.getByRole("button", { name: /港湾精选 · #1002/ })).toBeVisible();
  await expect(page.getByRole("button", { name: /#1001/ })).toHaveCount(0);
  expect((await page.request.get(new URL("/api/v1/local/orders/cedar-1001", base).href)).status()).toBe(404);
});

test("local offers reach the assistant and the public task can be restored only by its session", async ({ request, playwright }) => {
  const base = process.env.SHOPWISE_LOCAL_WEB_URL;
  test.skip(!base, "Requires an isolated instance with SHOPWISE_LOCAL_FIXTURES=true");
  const endpoint = (path: string) => new URL(path, base).href;
  const search = await request.get(endpoint("/api/v1/discovery?q=headphones"));
  expect(search.ok()).toBeTruthy();
  const batch = await search.json();
  const local = batch.sources.find((source: { provider: string }) => source.provider === "local");
  expect(local.offers).toHaveLength(9);
  expect(batch.matches).toContainEqual(expect.objectContaining({ offers: expect.arrayContaining([
    "local/cedar-electronics-01-1", "local/harbor-electronics-01-1",
  ]) }));
  const csrf = await (await request.get(endpoint("/api/csrf"))).json();
  const selected = local.offers.filter((offer: { variantId: string }) =>
    ["cedar-electronics-01-1", "harbor-electronics-01-1"].includes(offer.variantId));
  const turn = await request.post(endpoint("/api/v1/assistant/turn"), {
    headers: { [csrf.header]: csrf.token },
    data: { message: "比较这两款", references: selected.map(({ provider, variantId, shopId }: typeof selected[number]) => ({ provider, variantId, shopId })) },
  });
  expect(turn.ok()).toBeTruthy();
  const message = (await turn.text()).match(/event: message\ndata: ([^\n]+)/);
  expect(message).not.toBeNull();
  const result = JSON.parse(message![1]);
  expect(result.offers.map((offer: { shopId: string }) => offer.shopId).sort()).toEqual(["cedar", "harbor"]);
  const taskPath = endpoint(`/api/v1/assistant/tasks/${result.taskId}`);
  const restore = await request.get(taskPath);
  expect(restore.ok()).toBeTruthy();
  expect((await restore.json()).offers).toEqual(result.offers);
  const login = await request.post(endpoint("/api/login"), {
    headers: { [csrf.header]: csrf.token }, data: { username: "buyer", password: "ShopWise123!" },
  });
  expect(login.ok()).toBeTruthy();
  expect((await request.get(taskPath)).ok()).toBeTruthy();
  const signedInCsrf = await (await request.get(endpoint("/api/csrf"))).json();
  const logout = await request.post(endpoint("/api/logout"), { headers: { [signedInCsrf.header]: signedInCsrf.token } });
  expect(logout.ok()).toBeTruthy();
  expect((await request.get(taskPath)).ok()).toBeTruthy();
  const other = await playwright.request.newContext();
  try {
    expect((await other.get(taskPath)).status()).toBe(404);
  } finally {
    await other.dispose();
  }
});

test("shop assistant limits offers and orders to the shop and restores public offers after a reload", async ({ page }) => {
  const base = process.env.SHOPWISE_LOCAL_WEB_URL;
  test.skip(!base, "Requires an isolated instance with SHOPWISE_LOCAL_FIXTURES=true");
  await page.goto(new URL("/#/local", base).href);
  await page.getByRole("link", { name: "青杉百货", exact: true }).click();
  await expect(page.getByRole("heading", { name: "青杉百货" })).toBeVisible();
  await page.getByRole("button", { name: "选购助手", exact: true }).click();
  const ask = async (text: string) => {
    await page.getByRole("textbox", { name: "购物需求" }).fill(text);
    await page.getByRole("button", { name: "发送", exact: true }).click();
  };
  await ask("帮我找耳机");
  await expect(page.getByText("结果来自当前店铺的本地模拟目录。", { exact: true })).toBeVisible();
  await page.reload();
  await page.getByRole("button", { name: "选购助手", exact: true }).click();
  await expect(page.getByText("已恢复上次选购结果。", { exact: true })).toBeVisible();
  await ask("查订单 #1001");
  await expect(page.getByText("登录后可以查看你在这家店的模拟订单。", { exact: true })).toBeVisible();
  const login = page.locator(".assistant-auth");
  await login.getByLabel("账号").fill("buyer");
  await login.getByLabel("密码").fill("ShopWise123!");
  await login.getByRole("button", { name: "登录并继续查询" }).click();
  await expect(page.getByText(/LOCAL-CEDAR-1001-1/)).toBeVisible();
  await expect(page.locator(".assistant-thread")).not.toContainText("港湾精选");
  await page.getByRole("button", { name: "继续刚才的选购" }).click();
  await expect(page.getByText("已恢复上次选购结果。", { exact: true })).toHaveCount(2);
});

test("quote, split shipments, partial return and simulated refund use the same order", async ({ page, browser }) => {
  const base = process.env.SHOPWISE_LOCAL_WEB_URL;
  test.skip(!base, "Requires an isolated instance with SHOPWISE_LOCAL_FIXTURES=true");
  await page.goto(new URL("/#/local?sku=cedar-electronics-01-1", base).href);
  await page.getByLabel("买家或店员账号").fill("buyer");
  await page.getByLabel("密码").fill("ShopWise123!");
  await page.getByRole("button", { name: "登录查看订单" }).click();
  await page.getByLabel("数量", { exact: true }).fill("2");
  await page.getByLabel("配送城市").selectOption("拉萨");
  await page.getByRole("button", { name: "核对模拟报价" }).click();
  await expect(page.getByText(/运费 ¥48/)).toBeVisible();
  const confirmation = page.waitForResponse(response => /\/api\/v1\/local\/quotes\/[^/]+\/confirm$/.test(response.url()));
  await page.getByRole("button", { name: "确认模拟付款" }).click();
  const response = await confirmation;
  expect(response.ok()).toBeTruthy();
  const { orderId } = await response.json();
  expect(orderId).toBeTruthy();
  await expect(page.getByText(/模拟付款成功/)).toBeVisible();
  const csrf = await (await page.request.get(new URL("/api/csrf", base).href)).json();
  expect((await (await page.request.post(response.url(), { headers: { [csrf.header]: csrf.token }, data: {} })).json()).orderId).toBe(orderId);
  const orders: { id: string; number: string }[] = await (await page.request.get(new URL("/api/v1/local/orders", base).href)).json();
  expect(orders.filter(order => order.id === orderId)).toHaveLength(1);
  const number = orders.find(order => order.id === orderId)!.number;
  const orderLabel = new RegExp(`#${number} ·`);
  const staff = await browser.newPage();
  try {
    await staff.goto(new URL("/#/local", base).href);
    await staff.getByLabel("买家或店员账号").fill("staff");
    await staff.getByLabel("密码").fill("ShopWise123!");
    await staff.getByRole("button", { name: "登录查看订单" }).click();
    await staff.getByRole("button", { name: orderLabel }).click();
    for (const tracking of ["LOCAL-BROWSER-1", "LOCAL-BROWSER-2"]) {
      await staff.getByLabel("模拟运单号").fill(tracking);
      await staff.getByRole("button", { name: "登记包裹发货" }).click();
      await expect(staff.getByText(new RegExp(tracking))).toBeVisible();
    }
    await page.getByRole("button", { name: orderLabel }).click();
    await page.getByRole("listitem").filter({ hasText: "LOCAL-BROWSER-1" }).getByRole("button", { name: "确认收货" }).click();
    await expect(page.getByText(/已送达.*LOCAL-BROWSER-1/)).toBeVisible();
    await page.goto(new URL("/#/discover?shop=cedar", base).href);
    await page.getByRole("button", { name: "选购助手", exact: true }).click();
    const ask = async (message: string) => {
      await page.getByRole("textbox", { name: "购物需求" }).fill(message);
      await page.getByRole("button", { name: "发送", exact: true }).click();
    };
    await ask(`查订单 #${number}`);
    await expect(page.locator(".assistant-thread")).toContainText(`#${number}`);
    await ask("这单能退吗？");
    await page.getByLabel("退货原因").fill("测试只退一件");
    await page.getByRole("button", { name: "确认提交退货申请" }).click();
    await expect(page.getByText(/退货申请已提交/)).toBeVisible();
    await staff.reload();
    const item = staff.getByLabel("本店退货单").getByRole("listitem").filter({ hasText: `#${number} ` });
    await item.getByRole("button", { name: "同意退货" }).click();
    await item.getByRole("button", { name: "确认收退货" }).click();
    await item.getByRole("button", { name: "确认模拟退款" }).click();
    await expect(item).toContainText("已退款");
    await ask("转人工客服");
    await expect(page.locator(".assistant-thread")).toContainText(/已退 1 件/);
    await page.getByLabel("关联规格").selectOption("line-1");
    await page.getByLabel("需要人工核实的问题").fill("请核对这一笔模拟退款");
    const submitted = page.waitForRequest(request => /\/api\/v1\/assistant\/orders\/.*\/support$/.test(request.url()));
    await page.getByRole("button", { name: "确认提交人工工单" }).click();
    await expect(page.getByText(/人工工单已提交/)).toBeVisible();
    await expect(page.locator(".assistant-thread")).toContainText("请核对这一笔模拟退款");
    const request = await submitted;
    const context = await browser.newContext();
    try {
      const other = context.request;
      const token = await (await other.get(new URL("/api/csrf", base).href)).json();
      expect((await other.post(new URL("/api/login", base).href, {
        headers: { [token.header]: token.token }, data: { username: "buyer2", password: "ShopWise123!" },
      })).ok()).toBeTruthy();
      const otherToken = await (await other.get(new URL("/api/csrf", base).href)).json();
      expect((await other.post(request.url(), { headers: { [otherToken.header]: otherToken.token }, data: request.postDataJSON() })).status()).toBe(404);
    } finally { await context.close(); }
    await staff.getByRole("button", { name: "刷新工单" }).click();
    const ticket = staff.getByRole("listitem").filter({ hasText: `#${number} · 请核对这一笔模拟退款` });
    await ticket.getByLabel("回复买家").fill("已核对，一件商品的退款已到账。");
    await ticket.getByRole("button", { name: "发送工单回复" }).click();
    await ticket.getByRole("button", { name: "关闭工单" }).click();
    await ask("查售后进度");
    await expect(page.locator(".assistant-thread")).toContainText("已核对，一件商品的退款已到账。");
    await page.goto(new URL(`/#/local?order=${orderId}`, base).href);
    await page.getByRole("button", { name: "重新打开工单" }).click();
    await expect(page.getByRole("button", { name: "重新打开工单" })).toHaveCount(0);
  } finally {
    await staff.close();
  }
});

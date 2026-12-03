import { expect, test } from "@playwright/test";
import { createHmac } from "node:crypto";

test.use({ launchOptions: process.env.SHOPWISE_CHROME ? { executablePath: process.env.SHOPWISE_CHROME } : {} });

const shopA = "lantern-a.myshopify.com";
const shopB = "lantern-b.myshopify.com";

test("跨店选购、绑定后续问、部分退货与正确商家接手", async ({ page, browser }) => {
  const base = process.env.SHOPWISE_PRODUCT_WEB_URL;
  test.skip(!base, "通过 shopwise evaluate-product 启动隔离样例");
  test.setTimeout(90_000);
  await page.context().route("https://" + shopB + "/**", route => route.fulfill({ contentType: "text/plain; charset=utf-8", body: "样例商家购买页" }));
  const say = async (text: string) => {
    await page.getByLabel("购物需求").fill(text);
    await page.getByRole("button", { name: "发送", exact: true }).click();
  };
  await page.goto(base + "/#/discover");
  await page.getByRole("button", { name: "选购助手", exact: true }).click();
  await say("寄到杭州的阅读灯，三百元以内，不要白色");
  await expect(page.getByText(/收货地 杭州.*300/)).toBeVisible();
  const assistant = page.getByRole("complementary", { name: "选购助手" });
  await expect(assistant.getByRole("button", { name: /晴光阅读灯 · 白色/ })).toHaveCount(0);
  await expect(assistant.getByRole("button", { name: /晴光阅读灯 · 蓝色/ })).toBeVisible();
  await say("比较第1和第2款，哪款可调光？");
  await expect(assistant.getByText(/已重新核对候选规格/)).toBeVisible();
  await assistant.getByRole("button", { name: /晴光阅读灯 · 黑色/ }).filter({ hasText: /239/ }).last().click();
  const detail = page.locator(".market-detail");
  await detail.getByRole("button", { name: "核对最新报价" }).click();
  const [popup] = await Promise.all([page.waitForEvent("popup"), detail.getByRole("link", { name: /去 晚灯商店 购买/ }).click()]);
  await expect(popup.locator("body")).toContainText("样例商家购买页");
  await popup.close();
  await detail.getByRole("button", { name: "返回商品列表" }).click();

  await say("刚买的那盏灯发了吗？");
  await assistant.getByLabel("账号", { exact: true }).fill("buyer");
  await assistant.getByLabel("密码", { exact: true }).fill("ShopWise123!");
  await assistant.getByRole("button", { name: "登录并继续查询" }).click();
  await assistant.getByRole("button", { name: "绑定 Shopify 买家账号" }).click();
  await expect(assistant.getByText("测试物流 · B-ONLY")).toBeVisible();
  await expect(assistant.getByText("测试物流 · A-ONLY")).toHaveCount(0);
  await expect(assistant.getByText("测试物流 · B-PRIVATE")).toHaveCount(0);

  await say("两件里想退一件");
  await expect(assistant.getByText("签收后 14 天内可向商家申请。")).toBeVisible();
  await expect(assistant.getByLabel("退货数量")).toHaveValue("1");
  await assistant.getByLabel("退货原因").fill("有一盏不需要了");
  await assistant.getByRole("button", { name: "确认提交退货申请" }).click();
  const receipt = assistant.getByText(/退货申请已提交/);
  await expect(receipt).toBeVisible();
  const returnId = (await receipt.textContent())!.split(" · ")[1];

  await say("这笔订单转人工客服");
  await expect(assistant.getByText(/晚灯商店.*晴光阅读灯.*14 天/)).toBeVisible();
  await assistant.getByLabel(/的问题说明/).fill("请核对只退一盏");
  await assistant.getByRole("button", { name: "提交客服工单" }).click();
  await expect(assistant.getByText(/工单已提交/)).toBeVisible();

  const staff = await browser.newContext();
  try {
    const staffPage = await staff.newPage();
    await staffPage.goto(base + "/#/merchant");
    await staffPage.getByLabel("账号", { exact: true }).fill("staff");
    await staffPage.getByLabel("密码", { exact: true }).fill("ShopWise123!");
    await staffPage.getByRole("button", { name: "登录", exact: true }).click();
    await expect(staffPage.getByText("请核对只退一盏")).toBeVisible();
    await expect(staffPage.getByText(/晴光阅读灯.*14 天/)).toBeVisible();
    expect((await staff.request.get(base + "/api/v1/merchant/staff/support?shop=" + shopA)).status()).toBe(403);

    const staffCsrf = await (await staff.request.get(base + "/api/csrf")).json();
    const staffPost = (action: string, data: object) => staff.request.post(
      base + "/api/v1/merchant/staff/returns/" + returnId + "/" + action + "?shop=" + shopB,
      { headers: { [staffCsrf.header]: staffCsrf.token }, data },
    );
    expect((await staffPost("approve", {})).ok()).toBeTruthy();
    expect((await staffPost("receive", {})).ok()).toBeTruthy();
    expect((await staffPost("reconcile", { refundId: "gid://shopify/Refund/190" })).status()).toBe(409);
    const refund = JSON.stringify({
      admin_graphql_api_id: "gid://shopify/Refund/190", order_id: 800, created_at: new Date().toISOString(),
      refund_line_items: [{ line_item_id: 501, quantity: 1 }],
      transactions: [{ id: 901, kind: "refund", status: "success", amount: "239", currency: "CNY" }],
    });
    const eventHeaders = {
      "X-Shopify-Shop-Domain": shopB, "X-Shopify-Topic": "refunds/create", "X-Shopify-Event-Id": "fixture-refund",
      "X-Shopify-Hmac-Sha256": createHmac("sha256", "product-fixture-signature-lantern-b").update(refund).digest("base64"),
      "Content-Type": "application/json",
    };
    const webhook = (headers: Record<string, string>) => staff.request.post(
      process.env.SHOPWISE_PRODUCT_API_URL + "/webhooks/shopify", { headers, data: refund },
    );
    expect((await webhook({ ...eventHeaders, "X-Shopify-Shop-Domain": shopA })).status()).toBe(401);
    expect((await webhook(eventHeaders)).status()).toBe(204);
    expect((await webhook(eventHeaders)).status()).toBe(204);
    expect((await staffPost("reconcile", { refundId: "gid://shopify/Refund/190" })).ok()).toBeTruthy();
    await say("这笔订单退款进度");
    await expect(assistant.getByText(/退款 CNY 239/)).toBeVisible();
    await staffPage.getByRole("button", { name: "改由人工接收退货" }).click();
    await expect(staffPage.getByRole("button", { name: "恢复在线退货申请" })).toBeVisible();
    await say("这笔订单想退一件");
    await expect(assistant.getByText(/这家店当前由人工客服办理退货/)).toBeVisible();
    await staffPage.getByRole("button", { name: "恢复在线退货申请" }).click();
    await expect(staffPage.getByRole("button", { name: "改由人工接收退货" })).toBeVisible();
  } finally {
    await staff.close();
  }
  expect((await page.request.get(base + "/api/v1/merchant/orders?shop=" + shopB)).ok()).toBeTruthy();
});

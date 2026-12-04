<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { api, ApiError, money, states } from "../../lib/store";
import LocalSupportPanel from "./LocalSupportPanel.vue";

type Shop = { id: string; name: string; transactional: boolean };
type Offer = {
  id: string; shopName: string; model: string; title: string; variant: string; transactional: boolean;
  amountMinor: number; stock: number; shippingMinor: number; remoteShippingMinor: number; deliveryDays: number;
};
type Order = { id: string; number: string; shopName: string; status: string; totalMinor: number };
type Line = { id: string; title: string; variant: string; quantity: number; policyId: string; returnDays: number };
type Parcel = { id: string; status: string; quantity: number; tracking?: string };
type Refund = { id: string; amountMinor: number; quantity: number };
type ReturnCase = { id: string; status: string; quantity: number; number?: string };
type OrderDetails = Order & { lines: Line[]; packages: Parcel[]; refunds: Refund[]; returnCases: ReturnCase[];
  tickets: { id: string; status: string; reason: string; reply?: string }[] };
type Quote = { id: string; totalMinor: number; unitMinor: number; shippingMinor: number; quantity: number; orderId?: string; expiresAt: string };

const categories = ["数码", "服饰", "家居", "运动户外", "美妆个护", "办公文具"];
const labels = { ...states, PARTIALLY_SHIPPED: "部分发货", IN_TRANSIT: "运输中", PENDING: "待发货", DELIVERED: "已送达",
  RECEIVED: "店员已收退货", DECLINED: "已拒绝" } as Record<string, string>;
const shops = ref<Shop[]>([]), offers = ref<Offer[]>([]), selected = ref<Offer[]>([]), orders = ref<Order[]>([]);
const order = ref<OrderDetails | null>(null), buyer = ref("");
const staff = ref("");
const staffOrders = ref<Order[]>([]), staffReturns = ref<ReturnCase[]>([]);
const operationBusy = ref(false), operationError = ref("");
const lineId = ref(""), operationQuantity = ref(1), operationText = ref("");
let operationRequest: { key: string; id: string } | null = null;
const params = new URLSearchParams(location.hash.split("?")[1]);
const skuFromAssistant = params.get("sku") ?? "";
const orderFromAssistant = params.get("order");
const username = ref(""), password = ref(""), q = ref(skuFromAssistant), shopId = ref(""), category = ref("");
const ready = ref(false), loading = ref(false), accountBusy = ref(false);
const catalogError = ref(""), accountError = ref("");
const shownOffers = computed(() => offers.value.slice(0, 36));
let orderRequest = 0;
const checkout = ref<Offer | null>(null), quote = ref<Quote | null>(null);
const city = ref("杭州"), quantity = ref(1), checkoutBusy = ref(false), checkoutError = ref("");
let quoteAttempt: { key: string; id: string } | null = null;

function selectCheckout(item: Offer) {
  checkout.value = item;
  quote.value = null;
  checkoutError.value = "";
  quantity.value = 1;
  quoteAttempt = null;
}

async function getQuote() {
  if (!checkout.value || !buyer.value || checkoutBusy.value || accountBusy.value) return;
  const input = { skuId: checkout.value.id, quantity: quantity.value, city: city.value };
  const key = JSON.stringify(input);
  if (key !== quoteAttempt?.key) quoteAttempt = { key, id: crypto.randomUUID() };
  checkoutBusy.value = true;
  checkoutError.value = "";
  quote.value = null;
  try {
    quote.value = await api("/v1/local/quotes", "POST", { ...input, requestId: quoteAttempt.id });
  } catch (error) {
    checkoutError.value = (error as Error).message;
  } finally {
    checkoutBusy.value = false;
  }
}

async function confirmQuote() {
  if (!quote.value || checkoutBusy.value || accountBusy.value) return;
  checkoutBusy.value = true;
  checkoutError.value = "";
  try {
    quote.value = await api(`/v1/local/quotes/${quote.value.id}/confirm`, "POST", {});
    await loadOrders();
  } catch (error) {
    checkoutError.value = (error as Error).message;
    if (error instanceof ApiError && error.status === 409) {
      quote.value = null;
      quoteAttempt = null;
    }
  } finally {
    checkoutBusy.value = false;
  }
}

async function search() {
  if (loading.value) return;
  loading.value = true;
  catalogError.value = "";
  try {
    const params = new URLSearchParams({ q: q.value, shopId: shopId.value, category: category.value });
    offers.value = await api(`/v1/local/offers?${params}`);
  } catch (error) {
    catalogError.value = (error as Error).message;
  } finally {
    loading.value = false;
  }
}

function toggle(item: Offer) {
  if (selected.value.some(offer => offer.id === item.id)) {
    selected.value = selected.value.filter(offer => offer.id !== item.id);
  } else if (selected.value.length < 4) selected.value = [...selected.value, item];
}

async function loadOrders() {
  orders.value = await api("/v1/local/orders");
}

async function initBuyer(username: string) {
  buyer.value = username;
  await loadOrders();
  if (orderFromAssistant) await showOrder(orderFromAssistant);
}

async function loadStaff() {
  [staffOrders.value, staffReturns.value] = await Promise.all([api("/v1/local/staff/orders"), api("/v1/local/staff/returns")]);
}

async function signIn() {
  accountBusy.value = true;
  accountError.value = "";
  try {
    const identity = await api("/login", "POST", { username: username.value, password: password.value });
    if (identity.role === "STAFF") {
      staff.value = identity.username;
      await loadStaff();
    } else {
      await initBuyer(identity.username);
    }
  } catch (error) {
    accountError.value = (error as Error).message;
  } finally {
    accountBusy.value = false;
    password.value = "";
  }
}

async function signOut() {
  accountBusy.value = true;
  accountError.value = "";
  ++orderRequest;
  try {
    await api("/logout", "POST");
    orders.value = [];
    order.value = null;
    buyer.value = "";
    staff.value = "";
    staffOrders.value = [];
    staffReturns.value = [];
    quote.value = null;
    quoteAttempt = null;
  } catch (error) {
    accountError.value = (error as Error).message;
  } finally {
    accountBusy.value = false;
  }
}

async function showOrder(id: string) {
  const request = ++orderRequest;
  order.value = null;
  accountError.value = "";
  operationError.value = "";
  operationText.value = "";
  operationQuantity.value = 1;
  operationRequest = null;
  try {
    const detail: OrderDetails = await api(`/v1/local/${staff.value ? "staff/" : ""}orders/${encodeURIComponent(id)}`);
    if (request === orderRequest) {
      order.value = detail;
      lineId.value = detail.lines[0]?.id ?? "";
    }
  } catch (error) {
    if (request === orderRequest) accountError.value = (error as Error).message;
  }
}

async function updateOrder(action: "ship" | "return" | "receive", parcelId?: string) {
  if (!order.value || operationBusy.value || accountBusy.value) return;
  const id = order.value.id;
  const base = `/v1/local/${staff.value ? "staff/" : ""}orders/${encodeURIComponent(id)}`;
  const path = action === "ship" ? "/ship" : action === "return" ? "/returns" : `/parcels/${encodeURIComponent(parcelId!)}/receive`;
  const data = { lineId: lineId.value, quantity: operationQuantity.value,
    [action === "ship" ? "tracking" : "reason"]: operationText.value };
  const key = JSON.stringify([id, action, data]);
  if (key !== operationRequest?.key) operationRequest = { key, id: crypto.randomUUID() };
  operationBusy.value = true;
  operationError.value = "";
  try {
    await api(base + path, "POST", action === "receive" ? {} : { ...data, requestId: operationRequest.id });
    await showOrder(id);
    if (staff.value) await loadStaff();
    else await loadOrders();
  } catch (error) {
    operationError.value = (error as Error).message;
  } finally {
    operationBusy.value = false;
  }
}

async function processReturn(id: string, action: string) {
  if (operationBusy.value || accountBusy.value) return;
  operationBusy.value = true;
  operationError.value = "";
  try {
    await api(`/v1/local/staff/returns/${id}/${action}`, "POST", {});
    if (order.value) await showOrder(order.value.id);
    await loadStaff();
  } catch (error) {
    operationError.value = (error as Error).message;
  } finally {
    operationBusy.value = false;
  }
}

onMounted(async () => {
  try {
    shops.value = await api("/v1/local/shops");
    await search();
    const chosen = offers.value.find(offer => offer.id === skuFromAssistant && offer.transactional && offer.stock > 0);
    if (chosen) selectCheckout(chosen);
  } catch (error) {
    catalogError.value = error instanceof ApiError && error.status === 404 ? "此实例未启用本地多店数据。" : (error as Error).message;
  } finally {
    ready.value = true;
  }
  if (!shops.value.length) return;
  try {
    const identity = await api("/me");
    if (identity.role === "BUYER") {
      await initBuyer(identity.username);
    } else if (identity.role === "STAFF") {
      staff.value = identity.username;
      await loadStaff();
    }
  } catch (error) {
    if (!(error instanceof ApiError && error.status === 401)) accountError.value = (error as Error).message;
  }
});
</script>

<template>
  <main class="local-commerce">
    <header>
      <RouterLink to="/">ShopWise</RouterLink>
      <h1>本地多店商城</h1>
      <p>商品、价格、订单及物流均为模拟数据。</p>
    </header>
    <p v-if="catalogError" role="alert">{{ catalogError }}</p>
    <p v-if="!ready && !shops.length" role="status">正在加载商品目录…</p>
    <template v-if="shops.length">
      <section aria-labelledby="local-products">
        <h2 id="local-products">搜索与比较</h2>
        <nav class="local-shop-links" aria-label="店铺选购与服务">
          <RouterLink to="/discover">跨店选购助手</RouterLink>
          <RouterLink v-for="shop in shops" :key="shop.id" :to="{ path: '/discover', query: { shop: shop.id } }">{{ shop.name }}</RouterLink>
        </nav>
        <form class="local-form" @submit.prevent="search">
          <label>关键词<input v-model="q" maxlength="120" type="search" /></label>
          <label>品类<select v-model="category"><option value="">所有品类</option><option v-for="item in categories" :key="item">{{ item }}</option></select></label>
          <label>店铺<select v-model="shopId"><option value="">所有店铺</option><option v-for="shop in shops" :key="shop.id" :value="shop.id">{{ shop.name }}</option></select></label>
          <button :disabled="loading" type="submit">搜索商品</button>
        </form>
        <p role="status" v-if="!loading">共 {{ offers.length }} 个规格<span v-if="offers.length > shownOffers.length">，显示前 {{ shownOffers.length }} 个</span></p>
        <div v-if="selected.length" class="local-table" tabindex="0" aria-label="已选商品比较">
          <table>
            <caption>已选商品比较</caption>
            <thead><tr><th scope="col">商品／店铺</th><th scope="col">型号</th><th scope="col">商品价</th><th scope="col">常规运费</th><th scope="col">偏远地区运费</th></tr></thead>
            <tbody><tr v-for="item in selected" :key="item.id"><th scope="row">{{ item.title }} · {{ item.shopName }}</th><td>{{ item.model }}</td><td>{{ money(item.amountMinor / 100) }}</td><td>{{ money(item.shippingMinor / 100) }}</td><td>{{ money(item.remoteShippingMinor / 100) }}</td></tr></tbody>
          </table>
        </div>
        <div class="local-grid">
          <article v-for="item in shownOffers" :key="item.id">
            <p>{{ item.shopName }}</p><h3>{{ item.title }} · {{ item.variant }}</h3>
            <p>{{ money(item.amountMinor / 100) }} · {{ item.stock > 0 ? "有货" : "缺货" }}</p>
            <button :aria-label="`比较 ${item.title} ${item.variant} ${item.shopName}`" :aria-pressed="selected.some(offer => offer.id === item.id)" :disabled="selected.length >= 4 && !selected.some(offer => offer.id === item.id)" @click="toggle(item)">比较</button>
            <button v-if="item.transactional && item.stock > 0" :disabled="checkoutBusy" @click="selectCheckout(item)">选规格购买</button>
          </article>
        </div>
      </section>
      <section v-if="checkout" aria-labelledby="local-checkout">
        <h2 id="local-checkout">模拟结账</h2>
        <p>{{ checkout.shopName }} · {{ checkout.title }} · {{ checkout.variant }}</p>
        <p v-if="!buyer">登录买家账号后可核价。</p>
        <form v-else class="local-form" @submit.prevent="getQuote">
          <label>数量<input v-model.number="quantity" type="number" required min="1" max="999" :disabled="checkoutBusy" @input="quote = null" /></label>
          <label>配送城市<select v-model="city" :disabled="checkoutBusy" @change="quote = null"><option v-for="item in ['杭州', '上海', '北京', '深圳', '拉萨', '乌鲁木齐']" :key="item">{{ item }}</option></select></label>
          <button type="submit" :disabled="checkoutBusy">核对模拟报价</button>
        </form>
        <p v-if="checkoutError" role="alert">{{ checkoutError }}</p>
        <div v-if="quote" aria-live="polite">
          <p>商品 {{ money(quote.unitMinor * quote.quantity / 100) }} · 运费 {{ money(quote.shippingMinor / 100) }} · 合计 {{ money(quote.totalMinor / 100) }}</p>
          <p v-if="quote.orderId">模拟付款成功，订单已创建。可在下方查看。</p>
          <button v-else type="button" :disabled="checkoutBusy" @click="confirmQuote">确认模拟付款</button>
        </div>
      </section>
      <section aria-labelledby="local-orders">
        <h2 id="local-orders">{{ staff ? '本店履约与售后' : '我的订单' }}</h2>
        <p v-if="accountError" role="alert">{{ accountError }}</p>
        <form v-if="!buyer && !staff" class="local-form" @submit.prevent="signIn">
          <label>买家或店员账号<input v-model="username" autocomplete="username" required /></label>
          <label>密码<input v-model="password" type="password" autocomplete="current-password" required /></label>
          <button :disabled="accountBusy" type="submit">登录查看订单</button>
        </form>
        <template v-else>
          <button :disabled="accountBusy || checkoutBusy || operationBusy" @click="signOut">退出 {{ buyer || staff }}</button>
          <p v-if="!(staff ? staffOrders : orders).length">暂无订单。</p>
          <ul>
            <li v-for="item in staff ? staffOrders : orders" :key="item.id">
              <button :disabled="accountBusy || operationBusy" @click="showOrder(item.id)">{{ item.shopName ? item.shopName + ' · ' : '' }}#{{ item.number }} · {{ labels[item.status] || item.status }}</button>
            </li>
          </ul>
          <article v-if="order" aria-live="polite">
            <h3>{{ order.shopName }} · #{{ order.number }}</h3>
            <p>订单合计 {{ money(order.totalMinor / 100) }}</p>
            <ul><li v-for="line in order.lines" :key="line.id">{{ line.title }} · {{ line.variant }} × {{ line.quantity }} · 下单时的退货期限 {{ line.returnDays }} 天</li></ul>
            <h4>包裹</h4>
            <p v-if="!order.packages.length">暂无包裹记录。</p>
            <ul><li v-for="parcel in order.packages" :key="parcel.id">{{ labels[parcel.status] || parcel.status }} · {{ parcel.quantity }} 件<span v-if="parcel.tracking"> · {{ parcel.tracking }}</span>
              <button v-if="buyer && parcel.status === 'IN_TRANSIT'" :disabled="operationBusy" @click="updateOrder('receive', parcel.id)">确认收货</button>
            </li></ul>
            <h4 v-if="order.refunds.length">退款记录</h4>
            <ul v-if="order.refunds.length"><li v-for="refund in order.refunds" :key="refund.id">{{ refund.quantity }} 件，已退 {{ money(refund.amountMinor / 100) }}</li></ul>
            <p v-for="item in order.returnCases" :key="item.id">退货 {{ item.quantity }} 件 · {{ labels[item.status] || item.status }}</p>
            <form v-if="staff || order.packages.some(parcel => parcel.status === 'DELIVERED')" class="local-form" @submit.prevent="updateOrder(staff ? 'ship' : 'return')">
              <label>订单规格<select v-model="lineId"><option v-for="line in order.lines" :key="line.id" :value="line.id">{{ line.title }} · {{ line.variant }}</option></select></label>
              <label>处理件数<input v-model.number="operationQuantity" type="number" required min="1" /></label>
              <label>{{ staff ? '模拟运单号' : '退货原因' }}<input v-model="operationText" required :maxlength="staff ? 100 : 800" /></label>
              <button type="submit" :disabled="operationBusy">{{ staff ? '登记包裹发货' : '提交模拟退货' }}</button>
            </form>
            <LocalSupportPanel v-if="buyer" :order-id="order.id" :tickets="order.tickets" @updated="showOrder(order.id)" />
          </article>
          <p v-if="operationError" role="alert">{{ operationError }}</p>
          <ul v-if="staff && staffReturns.length" aria-label="本店退货单">
            <li v-for="item in staffReturns" :key="item.id">#{{ item.number }} · {{ item.quantity }} 件 · {{ labels[item.status] || item.status }}
              <template v-if="item.status === 'REQUESTED'"><button :disabled="operationBusy" @click="processReturn(item.id, 'approve')">同意退货</button><button :disabled="operationBusy" @click="processReturn(item.id, 'decline')">拒绝退货</button></template>
              <button v-if="item.status === 'APPROVED'" :disabled="operationBusy" @click="processReturn(item.id, 'receive')">确认收退货</button>
              <button v-if="item.status === 'RECEIVED'" :disabled="operationBusy" @click="processReturn(item.id, 'refund')">确认模拟退款</button>
            </li>
          </ul>
          <LocalSupportPanel v-if="staff" staff @select-order="showOrder" />
        </template>
      </section>
    </template>
  </main>
</template>

<style scoped>
.local-commerce { max-width: 1120px; margin: auto; padding: 3rem clamp(1rem, 4vw, 3rem); }
.local-commerce header, .local-commerce section { margin-block-end: 2.5rem; }
.local-commerce h1 { margin-block: .8rem .25rem; }
.local-commerce ul { padding-inline-start: 1.5rem; }
.local-commerce li { margin-block: .4rem; }
.local-form { display: flex; flex-wrap: wrap; align-items: end; gap: .75rem; }
.local-shop-links { display: flex; flex-wrap: wrap; gap: .75rem; margin-block: .75rem; }
.local-form label { display: grid; gap: .25rem; }
.local-form input, .local-form select, .local-commerce button { padding: .55rem .75rem; font: inherit; border: 1px solid #91a198; border-radius: .35rem; }
.local-commerce button { background: #f6faf7; color: #183d2c; }
.local-commerce button[aria-pressed="true"] { background: #183d2c; color: white; }
.local-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); gap: .75rem; }
.local-grid article { border: 1px solid #d8e1db; padding: 1rem; border-radius: .4rem; }
.local-grid h3 { margin: .25rem 0; }
.local-table { overflow-x: auto; margin-block: 1rem; }
.local-table table { border-collapse: collapse; text-align: start; }
.local-table caption { text-align: left; font-weight: 700; }
.local-table th, .local-table td { padding: .5rem; text-align: start; border-bottom: 1px solid #d8e1db; }
</style>

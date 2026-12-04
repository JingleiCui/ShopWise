<script setup lang="ts">
import { defineAsyncComponent, onMounted, ref } from "vue";
import { api } from "../lib/store";

defineProps<{ demo?: boolean }>();
const DemoStore = defineAsyncComponent(() => import("../features/demo/DemoStoreView.vue"));
const Discovery = defineAsyncComponent(() => import("../features/discovery/DiscoveryView.vue"));
const LocalStore = defineAsyncComponent(() => import("../features/local-commerce/LocalCommerceView.vue"));
const available = ref<boolean>();
const local = ref(false);
const failed = ref(false);

async function load() {
  failed.value = false;
  try {
    const settings = await api("/storefront");
    available.value = settings.demo === true;
    local.value = settings.local === true;
  } catch {
    failed.value = true;
  }
}

onMounted(load);
</script>

<template>
  <LocalStore v-if="local && !demo" />
  <DemoStore v-else-if="available" />
  <Discovery v-else-if="available === false && !demo" />
  <main v-else class="storefront-status">
    <h1>ShopWise</h1>
    <p v-if="failed" role="alert">暂时无法连接商城。</p>
    <p v-else-if="available === false">此环境提供在线商品与合作店服务。</p>
    <p v-else role="status">正在载入商城…</p>
    <button v-if="failed" type="button" @click="load">重试</button>
    <a v-if="failed || available === false" href="#/discover">浏览在线商品 →</a>
  </main>
</template>

<style scoped>
.storefront-status { margin: 4rem auto; width: min(90%, 42rem); }
.storefront-status a { margin-inline-start: 1rem; text-decoration: underline; }
</style>

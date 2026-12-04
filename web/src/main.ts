import { createApp } from "vue";
import { createPinia } from "pinia";
import { createRouter, createWebHashHistory, RouterView, type RouteRecordRaw } from "vue-router";
import StorefrontView from "./views/StorefrontView.vue";
import "./styles/base.css";
import "./styles/storefront.css";
const routes: RouteRecordRaw[] = [{ path:"/", component:StorefrontView },
  {path:"/discover",component:()=>import("./features/discovery/DiscoveryView.vue")},
  {path:"/local",component:()=>import("./features/local-commerce/LocalCommerceView.vue")},
  {path:"/merchant",component:()=>import("./features/merchant/MerchantView.vue")}];
routes.push({ path:"/demo", component:StorefrontView, props:{ demo: true } });
const router=createRouter({history:createWebHashHistory(),routes});
createApp(RouterView).use(createPinia()).use(router).mount("#app");

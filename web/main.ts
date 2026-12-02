import { createApp } from "vue";
import { createPinia } from "pinia";
import { createRouter, createWebHashHistory, RouterView, type RouteRecordRaw } from "vue-router";
import StorefrontView from "./StorefrontView.vue";
import "./base.css";
import "./storefront.css";
const routes: RouteRecordRaw[] = [{ path:"/", component:StorefrontView },
  {path:"/discover",component:()=>import("./DiscoveryView.vue")},
  {path:"/local",component:()=>import("./LocalCommerceView.vue")},
  {path:"/merchant",component:()=>import("./MerchantView.vue")}];
routes.push({ path:"/demo", component:StorefrontView, props:{ demo: true } });
const router=createRouter({history:createWebHashHistory(),routes});
createApp(RouterView).use(createPinia()).use(router).mount("#app");

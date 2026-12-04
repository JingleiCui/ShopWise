<script setup lang="ts">
import { ref, watch } from "vue";
import { api } from "../../lib/store";

type Ticket = { id: string; status: string; reason: string; reply?: string; orderId?: string; number?: string; orderStatus?: string };
const props = defineProps<{ orderId?: string; tickets?: Ticket[]; staff?: boolean }>();
const emit = defineEmits<{ updated: []; selectOrder: [id: string] }>();
const staffTickets = ref<Ticket[]>([]), reason = ref(""), replies = ref<Record<string, string>>({});
const busy = ref(false), error = ref("");
const labels: Record<string, string> = { OPEN: "待回复", ANSWERED: "已回复", CLOSED: "已关闭" };
let attempt: { key: string; id: string } | undefined;

async function staffList() {
  try {
    staffTickets.value = await api("/v1/local/staff/support");
  } catch (problem) {
    error.value = (problem as Error).message;
  }
}
watch(() => props.staff, enabled => { if (enabled) void staffList(); }, { immediate: true });
watch(() => props.orderId, () => { reason.value = ""; error.value = ""; attempt = undefined; });

async function submit(action: "open" | "reply" | "close" | "reopen", ticket?: Ticket) {
  if (busy.value) return;
  const orderId = props.orderId;
  const base = `/v1/local/orders/${encodeURIComponent(orderId ?? "")}/support`;
  const path = props.staff ? `/v1/local/staff/support/${ticket!.id}/${action}`
    : action === "reopen" ? `${base}/${ticket!.id}/reopen` : base;
  const key = JSON.stringify([orderId, reason.value.trim()]);
  if (key !== attempt?.key) attempt = { key, id: crypto.randomUUID() };
  const data = action === "open" ? { requestId: attempt.id, reason: reason.value.trim() }
    : action === "reply" ? { reply: replies.value[ticket!.id]?.trim() } : {};
  busy.value = true;
  error.value = "";
  try {
    await api(path, "POST", data);
    reason.value = "";
    attempt = undefined;
    if (props.staff) await staffList();
    else if (props.orderId === orderId) emit("updated");
  } catch (problem) {
    error.value = (problem as Error).message;
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <section v-if="staff || orderId" class="local-support" aria-label="人工工单">
    <h3>{{ staff ? '本店人工工单' : '联系本店人工' }}</h3>
    <p v-if="error" role="alert">{{ error }}</p>
    <button v-if="staff" type="button" :disabled="busy" @click="staffList">刷新工单</button>
    <form v-else @submit.prevent="submit('open')">
      <label>需要人工核实的问题<input v-model="reason" required maxlength="800" /></label>
      <button type="submit" :disabled="busy">提交人工工单</button>
    </form>
    <ul>
      <li v-for="ticket in staff ? staffTickets : tickets" :key="ticket.id">
        <strong>{{ ticket.number ? `#${ticket.number} · ` : '' }}{{ ticket.reason }}</strong> · {{ labels[ticket.status] }}
        <p v-if="ticket.reply">{{ ticket.reply }}</p>
        <button v-if="staff && ticket.orderId" type="button" @click="emit('selectOrder', ticket.orderId)">查看关联订单</button>
        <form v-if="staff && ticket.status !== 'CLOSED'" @submit.prevent="submit('reply', ticket)">
          <label>回复买家<input v-model="replies[ticket.id]" required maxlength="800" /></label>
          <button type="submit" :disabled="busy">发送工单回复</button>
          <button v-if="ticket.status === 'ANSWERED'" type="button" :disabled="busy" @click="submit('close', ticket)">关闭工单</button>
        </form>
        <button v-if="!staff && ticket.status !== 'OPEN'" type="button" :disabled="busy" @click="submit('reopen', ticket)">重新打开工单</button>
      </li>
    </ul>
  </section>
</template>

<style scoped>
.local-support { margin-block: 1.5rem; }
.local-support form { display: flex; align-items: end; gap: .5rem; flex-wrap: wrap; margin-block: .5rem; }
.local-support label { display: grid; gap: .25rem; }
.local-support input { padding: .55rem .75rem; font: inherit; border: 1px solid #91a198; border-radius: .35rem; }
</style>

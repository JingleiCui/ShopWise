<script setup lang="ts">
import { computed, ref } from "vue";
import { api } from "../../lib/store";
import type { LocalAssistantOrder } from "../../lib/discovery";

const props = defineProps<{ order: LocalAssistantOrder; taskId: string; preferred: string; disabled: boolean }>();
const emit = defineEmits<{ updated: [order: LocalAssistantOrder] }>();
const mode = ref<"returns" | "support" | null>(null);
const lineId = ref(""), quantity = ref(1), reason = ref("");
const busy = ref(false), error = ref(""), receipt = ref<{ id: string; status: string; mode: string }>();
const eligible = computed(() => props.order.lines.filter(line => line.returnableQuantity > 0));
const limit = computed(() => eligible.value.find(line => line.id === lineId.value)?.returnableQuantity ?? 0);
let sent: { key: string; requestId: string } | undefined;

function prepare(action: "returns" | "support") {
  mode.value = action;
  lineId.value = action === "returns" ? eligible.value[0]?.id ?? "" : "";
  quantity.value = 1;
  reason.value = "";
  error.value = "";
  receipt.value = undefined;
  sent = undefined;
}
if (props.preferred === "HANDOFF") prepare("support");
if (props.preferred === "RETURN" && eligible.value.length) prepare("returns");

async function confirm() {
  const action = mode.value;
  if (!action || !reason.value.trim() || busy.value || props.disabled) return;
  if (action === "returns" && (quantity.value < 1 || quantity.value > limit.value)) return;
  const body = { taskId: props.taskId, lineId: lineId.value || null,
    quantity: action === "returns" ? quantity.value : 0, reason: reason.value.trim() };
  const key = JSON.stringify([action, body]);
  if (sent?.key !== key) sent = { key, requestId: crypto.randomUUID() };
  busy.value = true;
  error.value = "";
  try {
    const result = await api(`/v1/assistant/orders/${encodeURIComponent(props.order.id)}/${action}`, "POST", {
      ...body, requestId: sent.requestId,
    });
    receipt.value = { id: result.id, status: result.status, mode: action };
    mode.value = null;
    emit("updated", result.order);
  } catch (failure) {
    error.value = (failure as Error).message;
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <div class="assistant-order-actions">
    <p v-if="receipt" role="status">{{ receipt.mode === 'returns' ? '退货申请已提交' : '人工工单已提交' }} · {{ receipt.id }}</p>
    <template v-if="!mode">
      <button v-if="eligible.length" class="market-action secondary compact" :disabled="disabled || busy" @click="prepare('returns')">申请退货</button>
      <p v-else-if="preferred === 'RETURN'">当前订单没有可退件数。</p>
      <button class="market-action secondary compact" :disabled="disabled || busy" @click="prepare('support')">提交人工问题</button>
    </template>
    <form v-else class="assistant-auth" @submit.prevent="confirm">
      <label>关联规格<select v-model="lineId" :disabled="busy" @change="quantity = 1">
        <option v-if="mode === 'support'" value="">整笔订单</option>
        <option v-for="line in mode === 'returns' ? eligible : order.lines" :key="line.id" :value="line.id">
          {{ line.title }} · {{ line.variant }}{{ mode === 'returns' ? `，可退 ${line.returnableQuantity} 件，期限 ${line.returnDays} 天` : '' }}
        </option>
      </select></label>
      <label v-if="mode === 'returns'">退货数量<input v-model.number="quantity" type="number" min="1" :max="limit" required :disabled="busy" /></label>
      <label>{{ mode === 'returns' ? '退货原因' : '需要人工核实的问题' }}<input v-model="reason" required maxlength="800" :disabled="busy" /></label>
      <p v-if="error" role="alert">{{ error }}</p>
      <button type="submit" class="market-action primary" :disabled="busy || disabled || !reason.trim()">
        {{ mode === 'returns' ? '确认提交退货申请' : '确认提交人工工单' }}
      </button>
      <button type="button" class="market-action text-action compact" :disabled="busy" @click="mode = null">取消</button>
    </form>
  </div>
</template>

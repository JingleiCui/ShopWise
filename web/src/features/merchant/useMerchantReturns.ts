import { ref } from "vue";
import { api } from "../../lib/store";
import { merchantPath } from "../../lib/discovery";

type Line = { id:string; title:string; quantity:number };
export type Order = { id:string; name:string; returnableLines?:Line[] };
type Return = { id:string; orderId:string; lineId:string; quantity:number; reason:string; status:string;
  staffNote?:string; refundAmount?:number; refundCurrency?:string };

export function useMerchantReturns(props: { staff: boolean; shop?: string }) {
  const rows=ref<Return[]>([]), orderId=ref(""), lineId=ref(""), quantity=ref(1), reason=ref("");
  const notes=ref<Record<string,string>>({}), receipts=ref<Record<string,string>>({});
  const pending=ref<{ id:string; body:string }>();
  const busy=ref(false), error=ref("");
  const buyerPath="/v1/merchant/returns", staffPath="/v1/merchant/staff/returns";

  async function refresh() { rows.value=await api(merchantPath(props.staff?staffPath:buyerPath, props.shop)); }
  async function run(action:()=>Promise<void>) {
    if (busy.value) return;
    busy.value=true; error.value="";
    try { await action(); } catch (e) { error.value=(e as Error).message; } finally { busy.value=false; }
  }
  async function submit() {
    const data={orderId:orderId.value,lineId:lineId.value,quantity:quantity.value,reason:reason.value};
    const body=JSON.stringify(data);
    if (pending.value?.body!==body) pending.value={id:crypto.randomUUID(),body};
    await api(merchantPath(buyerPath, props.shop),"POST",{...data,requestId:pending.value.id});
    pending.value=undefined; reason.value=""; quantity.value=1;
    await refresh();
  }
  async function decide(row:Return,action:string) {
    await api(merchantPath(staffPath+"/"+row.id+"/"+action, props.shop),"POST",{note:notes.value[row.id]?.trim()||null,
      refundId:receipts.value[row.id]?.trim()||null});
    await refresh();
  }
  return { rows, orderId, lineId, quantity, reason, notes, receipts, busy, error, refresh, run, submit, decide };
}

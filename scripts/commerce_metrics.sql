-- Run with psql -X -v days=7 -f scripts/commerce_metrics.sql against the intended ShopWise database.
-- Only counts and ratios are returned. Source data stays in the database.
\if :{?days}
\else
\set days 7
\endif

begin read only;
with report_window as (
  select now() - make_interval(days => greatest(1, least(30, :'days'::int))) as since
), replies as (
  select m.thread_id, m.created_at, m.payload
  from chat_messages m, report_window w
  where m.role='assistant' and m.created_at>=w.since
), demo_recommendations as (
  select count(*) as replies, count(distinct thread_id) as conversations
  from replies
  where case when jsonb_typeof(payload->'products')='array'
             then jsonb_array_length(payload->'products')>0 else false end
), demo_quotes as (
  select distinct q.id from replies r
  join chat_threads t on t.id=r.thread_id
  join quotes q on q.id=(r.payload#>>'{quote,id}') and q.buyer=t.buyer
), demo_funnel as (
  select count(*) as quotes, count(o.id) as confirmed_orders,
         count(o.id) filter (where exists (
           select 1 from order_events e where e.order_id=o.id and e.status='PAID'
         )) as simulated_payments
  from demo_quotes q left join orders o on o.quote_id=q.id
), support as (
  select count(*) filter (where payload ? 'supportKind') as replies,
         count(*) filter (where payload ? 'supportResolvedAt') as explicitly_resolved,
         count(*) filter (where payload->>'handoff'='true') as handoffs
  from replies
), repeated as (
  select count(*) as same_kind_repeat_groups from (
    select thread_id, created_at::date, payload->>'supportKind'
    from replies where payload ? 'supportKind'
    group by 1,2,3 having count(*)>1
  ) repeats
), merchant_funnel as (
  select count(*) filter (where eligible) as quotes,
         count(handed_off_at) as checkout_links_issued,
         count(paid_at) as matched_paid_orders
  from merchant_checkout_attribution a, report_window w where a.created_at>=w.since
), merchant_support_counts as (
  select count(*) as tickets, count(*) filter(where status in ('ANSWERED','CLOSED')) as answered,
         count(*) filter(where status='CLOSED') as closed
  from merchant_support s, report_window w where s.created_at>=w.since
), shop_checkout as (
  select shop, count(*) filter (where eligible) as quotes, count(handed_off_at) as links,
         count(paid_at) as payments
  from merchant_checkout_attribution a, report_window w where a.created_at>=w.since
  group by shop
), shop_support as (
  select shop, count(*) as tickets, count(*) filter(where status='CLOSED') as closed,
         percentile_cont(0.5) within group (order by extract(epoch from (updated_at-created_at)))
           filter(where status='CLOSED') as median_seconds_to_close
  from merchant_support s, report_window w where s.created_at>=w.since
  group by shop
), shop_metrics as (
  select jsonb_object_agg(shop, jsonb_build_object(
    'quotes',coalesce(c.quotes,0), 'checkoutLinksIssued',coalesce(c.links,0),
    'matchedPaidOrders',coalesce(c.payments,0), 'tickets',coalesce(s.tickets,0), 'closed',coalesce(s.closed,0),
    'medianSecondsToClose',s.median_seconds_to_close
  )) as shops
  from shop_checkout c full join shop_support s using(shop)
)
select jsonb_pretty(jsonb_build_object(
  'windowStart',w.since,
  'demoShopping',to_jsonb(d) || to_jsonb(f),
  'demoSupport',to_jsonb(s) || to_jsonb(r) || jsonb_build_object('explicitResolutionShare',
      round(s.explicitly_resolved::numeric / nullif(s.replies,0),4)),
  'merchantCheckout',to_jsonb(m) || jsonb_build_object('matchedPaidPerIssuedLink',
      round(m.matched_paid_orders::numeric / nullif(m.checkout_links_issued,0),4)),
  'merchantSupport',to_jsonb(ms),
  'merchantByShop',coalesce(sm.shops,'{}'::jsonb)
))
from report_window w cross join demo_recommendations d cross join demo_funnel f
cross join support s cross join repeated r cross join merchant_funnel m cross join merchant_support_counts ms cross join shop_metrics sm;
commit;

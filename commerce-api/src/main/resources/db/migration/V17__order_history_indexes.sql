create index orders_history on orders(created_at desc,id desc);
create index orders_buyer_history on orders(buyer,created_at desc,id desc);
create index order_events_history on order_events(order_id,id);
create index returns_order_sku_active on returns(order_id,sku_id) where status<>'REJECTED';

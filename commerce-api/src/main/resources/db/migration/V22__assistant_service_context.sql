alter table local_return add column assistant_task_id uuid;
alter table local_ticket add column assistant_task_id uuid;
alter table local_ticket add column line_id text;
alter table local_ticket add constraint local_ticket_order_line
    foreign key (order_id,line_id) references local_order_line(order_id,id);

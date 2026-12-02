package com.shopwise;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class MerchantAssistant {
    private static final String SELECTED = MerchantAssistant.class.getName() + ".order";
    private static final Pattern ORDER_NUMBER =
        Pattern.compile("(?:#|订单(?:号)?[：:\\s]*#?)((?=[A-Za-z0-9-]{0,24}[0-9])[A-Za-z0-9-]{1,25})(?![A-Za-z0-9-])");
    private static final Pattern RETURNS = Pattern.compile("售后|退换货进度|退款|退货.{0,8}(状态|进度|记录|处理|到哪)|\\b(my return|refund status)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRACKING = Pattern.compile("物流|快递|运单|发货了吗|寄出了吗|包裹.{0,8}(到哪|签收)|签收了吗|我.{0,8}买的.{0,12}到哪|\\b(track my|my parcel|tracking number)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORDERS = Pattern.compile("我的订单|订单号|下过的订单|查.{0,6}订单|订单.{0,8}(进度|状态|哪里|到哪)|订单[？?]?$|\\b(my (latest |recent )?orders?|order status)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern LATEST = Pattern.compile("最近|最新|最后一[个笔单]|\\b(latest|recent)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACCOUNT = Pattern.compile("我的账户|我的账号|账户信息|我是谁|我的用户名|绑定.{0,8}(店|账号)|\\bmy account\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern HANDOFF = Pattern.compile("转人工|人工客服|客服介入|联系.{0,5}客服|\\b(human agent|contact support)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELECTED_ORDER = Pattern.compile("这笔|那笔|这单|那单|该订单|这张订单|这(?:个)?订单|它");
    private static final Pattern BEFORE_PURCHASE = Pattern.compile("(?:商品|这款|这个|商家).{0,12}(?:物流政策|运费|退款政策|售后政策|售后规则)");

    private final ShopifyBuyerBinding binding;
    private final ShopifyOrderInbox orders;
    private final MerchantReturns returns;

    MerchantAssistant(ShopifyBuyerBinding binding, ShopifyOrderInbox orders, MerchantReturns returns) {
        this.binding = binding;
        this.orders = orders;
        this.returns = returns;
    }

    enum Intent { ORDER, TRACKING, RETURN, ACCOUNT, HANDOFF }

    static String orderNumber(String message) {
        var matcher = ORDER_NUMBER.matcher(message);
        return matcher.find() ? matcher.group(1) : null;
    }

    static Intent intent(String message) {
        if (HANDOFF.matcher(message).find()) return Intent.HANDOFF;
        if (BEFORE_PURCHASE.matcher(message).find() && !ORDERS.matcher(message).find()) return null;
        if (RETURNS.matcher(message).find()) return Intent.RETURN;
        if (TRACKING.matcher(message).find()) return Intent.TRACKING;
        if (ORDERS.matcher(message).find() || ORDER_NUMBER.matcher(message).find()) return Intent.ORDER;
        if (ACCOUNT.matcher(message).find()) return Intent.ACCOUNT;
        return null;
    }

    record Parcel(String carrier, String trackingNumber) {}
    record OrderCard(String number, String payment, String fulfillment, List<Parcel> parcels) {}
    record ReturnCard(String id, String orderNumber, String status, int quantity, String updatedAt,
                      String refundAmount, String refundCurrency) {}
    record SupportDraft(String orderId, String number, String fulfillment) {}
    record Reply(String text, String serviceAction, List<OrderCard> orders, List<ReturnCard> returns,
                 Map<String, Object> filters, List<Object> offers, SupportDraft supportDraft) {
        Reply(String text, String action, List<OrderCard> orders, List<ReturnCard> returns) {
            this(text, action, orders, returns, Map.of(), List.of(), null);
        }
    }

    Reply answer(Intent intent, String question, Authentication buyer, HttpSession session, HttpServletResponse response) {
        if (buyer == null) return message("登录后可查询本人账户或合作店订单。", "login");
        if (SessionController.staff(buyer)) return message("请使用买家账号查询本人订单。", null);
        var status = binding.status(buyer, response);
        if (intent == Intent.ACCOUNT) {
            String account = "当前商城账号 " + buyer.getName() + "，角色为买家。";
            if (Boolean.TRUE.equals(status.get("bound"))) return message(account+"已绑定 Shopify 买家账号。","merchant");
            return Boolean.TRUE.equals(status.get("enabled"))
                ? message(account+"尚未绑定 Shopify 买家账号。","bind")
                : message(account+"当前环境尚未开放合作店账号绑定。",null);
        }
        if (!Boolean.TRUE.equals(status.get("bound"))) {
            session.removeAttribute(SELECTED);
            return Boolean.TRUE.equals(status.get("enabled"))
                ? message("请先绑定你的 Shopify 买家账号，再查询订单、物流和售后。", "bind")
                : message("当前环境尚未开放合作店账号绑定。你仍可查询在线商品。", null);
        }
        var owned = orders.orders(buyer, response);
        var number = ORDER_NUMBER.matcher(question);
        boolean explicit = number.find();
        JsonNode selected = null;
        if (explicit) {
            String wanted = number.group(1);
            selected = owned.stream().filter(o -> wanted.equalsIgnoreCase(read(o, "name").replaceFirst("^#", "")))
                .findFirst().orElse(null);
            if (selected == null) return message("未找到可查询的这笔订单，请核对订单号或查看我的订单。", "merchant");
        } else if (LATEST.matcher(question).find() && !owned.isEmpty()) {
            selected = owned.stream().max(Comparator.comparing(MerchantAssistant::createdAt)).orElse(owned.get(0));
        } else if (!question.contains("我的订单") || intent != Intent.ORDER) {
            Object id = session.getAttribute(SELECTED);
            selected = owned.stream().filter(o -> read(o, "id").equals(id)).findFirst().orElse(null);
            if (selected == null && owned.size() == 1) selected = owned.get(0);
        }

        if (selected != null) session.setAttribute(SELECTED, read(selected, "id"));
        if (intent == Intent.HANDOFF && selected != null) {
            var order = card(selected);
            return new Reply("可以为这笔订单登记客服工单。请补充问题并确认提交。",
                "merchant", List.of(order), List.of(), Map.of(), List.of(),
                new SupportDraft(read(selected,"id"),order.number(),order.fulfillment()));
        }
        if (intent == Intent.RETURN) {
            boolean oneOrder = explicit || SELECTED_ORDER.matcher(question).find();
            return returnProgress(buyer, owned, oneOrder ? selected : null);
        }
        if (selected == null) {
            if (owned.isEmpty()) return message("商家暂未同步到属于你的订单。可去合作店查看或稍后重试。", "merchant");
            var candidates = owned.stream().limit(5).map(MerchantAssistant::card).toList();
            return new Reply("请选择一笔订单。以下按商家最近更新时间排列。", "merchant", candidates, List.of());
        }
        var card = card(selected);
        String text = intent == Intent.TRACKING
            ? card.parcels().isEmpty()
                ? "商家尚未提供运单号。以下是已同步的履约状态。"
                : "以下是商家已同步的运单信息。运输轨迹请向承运商查询。"
            : "以下是商家最近同步的订单状态。";
        return new Reply(text, "merchant", List.of(card), List.of());
    }

    private Reply returnProgress(Authentication buyer, List<JsonNode> owned, JsonNode selected) {
        var names = new HashMap<String, String>();
        for (var order : owned) names.put(read(order, "id"), read(order, "name"));
        String orderId = selected == null ? null : read(selected, "id");
        var cases = returns.own(buyer).stream()
            .filter(row -> names.containsKey(row.get("orderId")) && (orderId == null || orderId.equals(row.get("orderId"))))
            .limit(10)
            .map(row -> new ReturnCard(
                value(row, "id"), names.get(row.get("orderId")), returnState(value(row, "status")),
                ((Number) row.get("quantity")).intValue(), value(row, "updatedAt"),
                value(row, "refundAmount"), value(row, "refundCurrency")))
            .toList();
        return new Reply(cases.isEmpty() ? "当前没有可查询的售后记录。" : "以下是已同步的合作店售后进度。",
            "merchant", selected == null ? List.of() : List.of(card(selected)), cases);
    }

    private static Reply message(String text, String action) {
        return new Reply(text, action, List.of(), List.of());
    }

    private static OrderCard card(JsonNode order) {
        var parcels = new ArrayList<Parcel>();
        for (var parcel : order.path("fulfillments")) {
            String tracking = read(parcel, "tracking_number");
            String status = read(parcel, "status");
            if (!tracking.isBlank() && !List.of("cancelled", "canceled", "error", "failure").contains(status))
                parcels.add(new Parcel(read(parcel, "tracking_company"), tracking));
        }
        String fulfilment = switch (read(order, "fulfillment_status")) {
            case "fulfilled" -> "已发货";
            case "partial", "partially_fulfilled" -> "部分发货";
            case "unfulfilled", "unshipped", "pending_fulfillment" -> "待发货";
            case "in_progress" -> "发货处理中";
            case "on_hold" -> "履约暂缓";
            default -> parcels.isEmpty() ? "商家尚未提供履约状态" : "已有运单";
        };
        if (!read(order, "cancelled_at").isBlank()) fulfilment = "订单已取消";
        String payment = switch (read(order, "financial_status")) {
            case "paid" -> "已付款";
            case "pending" -> "待付款";
            case "partially_paid" -> "部分付款";
            case "authorized" -> "已授权付款";
            case "refunded" -> "已退款";
            case "partially_refunded" -> "部分退款";
            case "voided" -> "付款已撤销";
            default -> "商家尚未提供支付状态";
        };
        return new OrderCard(read(order, "name"), payment, fulfilment, List.copyOf(parcels));
    }

    private static String returnState(String state) {
        return switch (state) {
            case "REQUESTED" -> "待审核";
            case "APPROVED" -> "已批准，待商家收货";
            case "DECLINED" -> "未批准";
            case "RECEIVED" -> "已收货，待核对退款";
            case "REFUNDED" -> "退款已核实";
            default -> "状态待确认";
        };
    }

    private static String read(JsonNode object, String key) {
        return object.path(key).asString("");
    }

    private static Instant createdAt(JsonNode order) {
        String value = read(order, "created_at");
        if (value.isBlank()) return Instant.MIN;
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException invalid) {
            return Instant.MIN;
        }
    }

    private static String value(Map<String, Object> row, String key) {
        return Objects.toString(row.get(key), "");
    }
}

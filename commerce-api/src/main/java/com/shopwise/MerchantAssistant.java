package com.shopwise;

import com.shopwise.aftersales.returns.MerchantReturnService;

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
    private static final Pattern RETURNS = Pattern.compile("售后|退换货进度|退款|退货.{0,8}(状态|进度|记录|处理|到哪)|查.{0,4}售后|\\b(my return|refund status)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRACKING = Pattern.compile("物流|快递|运单|发货了吗|(?:(?:刚买|我买|下单的).{0,20}(?:发了|发出|寄了|到哪))|寄出了吗|买的.{0,16}寄了没|我的订单发到哪|包裹.{0,8}(到哪|签收)|签收了吗|我.{0,8}买的.{0,12}到哪|\\b(track my|my parcel|tracking number)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ORDERS = Pattern.compile("我的订单|订单号|下过的订单|查.{0,6}订单|订单.{0,8}(进度|状态|哪里|到哪)|订单[？?]?$|\\b(my (latest |recent )?orders?|order status)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern LATEST = Pattern.compile("最近|最新|最后一[个笔单]|\\b(latest|recent)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACCOUNT = Pattern.compile("我的账户|我的账号|账户信息|我是谁|我的用户名|绑定.{0,10}(店|账号|账户)|\\bmy account\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern HANDOFF = Pattern.compile("转人工|人工客服|客服介入|联系.{0,10}客服|\\b(human agent|contact support)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELECTED_ORDER = Pattern.compile("这笔|那笔|这单|那单|该订单|这张订单|这(?:个)?订单|它");
    private static final Pattern BEFORE_PURCHASE = Pattern.compile("(?:商品|这款|这个|商家).{0,12}(?:物流政策|运费|退款政策|售后政策|售后规则)");

    private static final Pattern APPLY = Pattern.compile("(?:我想|想|想再|我要|申请|提交|发起|办理|帮我)退(?:货|这|其中|一|两|二|三|[1-9])|退[一二两三四五六七八九1-9].{0,3}(?:件|个)");
    private static final Pattern PRE_SALE = Pattern.compile("想找|帮我找|推荐|想买|买之前|(?:这[两几]?款|商品).{0,10}(?:发货|退货|配送|能退|退款|售后)");
    private final ShopifyBuyerBinding binding;
    private final ShopifyOrderInbox orders;
    private final MerchantReturnService returns;
    private final MerchantRegistry merchants;
    private final MerchantControls controls;

    MerchantAssistant(ShopifyBuyerBinding binding, ShopifyOrderInbox orders, MerchantReturnService returns,
                      MerchantRegistry merchants, MerchantControls controls) {
        this.binding = binding;
        this.orders = orders;
        this.returns = returns;
        this.merchants = merchants;
        this.controls = controls;
    }

    enum Intent { ORDER, TRACKING, RETURN, APPLY_RETURN, ACCOUNT, HANDOFF }

    static String orderNumber(String message) {
        var matcher = ORDER_NUMBER.matcher(message);
        return matcher.find() ? matcher.group(1) : null;
    }

    static Intent intent(String message) {
        if (HANDOFF.matcher(message).find()) return Intent.HANDOFF;
        if ((BEFORE_PURCHASE.matcher(message).find() || PRE_SALE.matcher(message).find())
            && !ORDERS.matcher(message).find() && !ORDER_NUMBER.matcher(message).find()) return null;
        if (APPLY.matcher(message).find()) return Intent.APPLY_RETURN;
        if (RETURNS.matcher(message).find()) return Intent.RETURN;
        if (TRACKING.matcher(message).find()) return Intent.TRACKING;
        if (ORDERS.matcher(message).find() || ORDER_NUMBER.matcher(message).find()) return Intent.ORDER;
        if (ACCOUNT.matcher(message).find()) return Intent.ACCOUNT;
        return null;
    }

    record Parcel(String carrier, String trackingNumber) {}
    record OrderCard(String id, String shop, String shopName, String number,
                     String payment, String fulfillment, List<Parcel> parcels) {}
    record ReturnCard(String id, String shop, String orderNumber, String status, int quantity,
                      String updatedAt, String refundAmount, String refundCurrency) {}
    record SupportDraft(String shop, String orderId, String number, String fulfillment, String context) {}
    record ReturnLine(String id, String title, int maxQuantity) {}
    record ReturnDraft(String shop, String orderId, String number, List<ReturnLine> lines, String policy) {}
    record Reply(String text, String serviceAction, List<OrderCard> orders, List<ReturnCard> returns,
                 Map<String, Object> filters, List<Object> offers, SupportDraft supportDraft,
                 ReturnDraft returnDraft, String shop, List<MerchantRegistry.Shop> shops) {}
    private record Owned(MerchantRegistry.Merchant merchant, JsonNode order) {
        String shop() { return merchant.domain(); }
        String id() { return read(order, "id"); }
        OrderCard card() { return MerchantAssistant.card(order, merchant.info()); }
    }

    Reply answer(Intent intent, String question, Authentication buyer, HttpSession session,
                 String requestedShop, String requestedOrder, String variantId) {
        if (buyer == null) return message("登录后可继续查询本人订单。", "login");
        if (SessionController.staff(buyer)) return message("请使用买家账号查询本人订单。", null);
        String selectedShop = Objects.toString(session.getAttribute(SELECTED + ".shop"), "");
        String selectedId = Objects.toString(session.getAttribute(SELECTED), "");
        var shop = requestedShop == null ? null : merchants.resolve(requestedShop);
        if (shop == null && SELECTED_ORDER.matcher(question).find()) shop = merchants.find(selectedShop);
        if (shop == null && intent == Intent.ACCOUNT) shop = merchants.resolve(null);
        var scope = shop == null ? merchants.registered() : List.of(shop);
        var linked = scope.stream().filter(store -> Boolean.TRUE.equals(binding.status(buyer, store).get("bound"))).toList();
        if (linked.isEmpty()) {
            var available = scope.stream().filter(store -> store.info().binding()).map(MerchantRegistry.Merchant::info).toList();
            String target = available.size() == 1 ? available.get(0).shop() : null;
            String instruction = available.isEmpty() ? "当前商家暂未开放订单身份绑定。"
                : available.size() == 1 ? "请先绑定该商家账号，回来后继续当前问题。" : "请选择订单所属商家，再绑定买家账号。";
            return reply(instruction, available.isEmpty() ? null : "bind", List.of(), List.of(), null, null, target, available);
        }
        if (intent == Intent.ACCOUNT) {
            return reply("已绑定 " + linked.stream().map(store -> store.info().name()).collect(java.util.stream.Collectors.joining("、")) + "。",
                "merchant", List.of(), List.of(), null, null, linked.get(0).domain(), List.of());
        }
        var matcher = ORDER_NUMBER.matcher(question);
        String number = matcher.find() ? matcher.group(1) : null;
        List<Owned> choices = new ArrayList<>();
        for (var store : linked) {
            for (var order : orders.owned(buyer, store.domain(), number, requestedOrder)) choices.add(new Owned(store, order));
        }
        if (variantId != null && requestedOrder == null && number == null && question.contains("买")) {
            var knownMatches = choices.stream().filter(item -> item.order().path("productVariants").valueStream()
                .anyMatch(variant -> variantId.equals(variant.asString()))).toList();
            if (!knownMatches.isEmpty()) choices = new ArrayList<>(knownMatches);
        }
        choices.sort(Comparator.comparing((Owned item) -> createdAt(item.order())).reversed());
        boolean latest = LATEST.matcher(question).find() && number == null && requestedOrder == null;
        Owned selected = choices.size() == 1 || latest && !choices.isEmpty() ? choices.get(0) : null;
        if (selected == null && number == null && requestedOrder == null && SELECTED_ORDER.matcher(question).find()
            && !question.contains("刚买")) {
            selected = choices.stream().filter(item -> item.shop().equals(selectedShop) && item.id().equals(selectedId)).findFirst().orElse(null);
        }
        if (selected != null) {
            session.setAttribute(SELECTED, selected.id());
            session.setAttribute(SELECTED + ".shop", selected.shop());
        }
        if (intent == Intent.RETURN && (selected != null || number == null && requestedOrder == null && !SELECTED_ORDER.matcher(question).find())) {
            return returnProgress(buyer, linked, selected);
        }
        if (selected == null) {
            if (!choices.isEmpty()) {
                return reply("请选择一笔订单。", "merchant", choices.stream().limit(10).map(Owned::card).toList(),
                    List.of(), null, null, shop == null ? null : shop.domain(),
                    scope.stream().filter(store -> store.info().binding()).map(MerchantRegistry.Merchant::info).toList());
            }
            return reply("未找到可查询的本人订单。可核对商家、订单号和同步进度。", "merchant",
                List.of(), List.of(), null, null, shop == null ? null : shop.domain(),
                scope.stream().filter(store -> store.info().binding()).map(MerchantRegistry.Merchant::info).toList());
        }
        var card = selected.card();
        boolean paused = intent == Intent.APPLY_RETURN && controls.paused(selected.shop());
        if (intent == Intent.HANDOFF || paused) {
            String titles = orderTitles(selected.order());
            String context = selected.merchant().info().name() + " " + card.number() + " · " + card.fulfillment()
                + (titles.isBlank() ? "" : " · " + titles)
                + (selected.merchant().returnPolicy().isBlank() ? "" : " · 商家政策：" + selected.merchant().returnPolicy());
            return reply(paused ? "这家店当前由人工客服办理退货。请确认提交工单。"
                : "请确认是否把订单与问题交给该商家客服。", "merchant", List.of(card), List.of(),
                new SupportDraft(selected.shop(), card.id(), card.number(), card.fulfillment(), context),
                null, selected.shop(), List.of());
        }
        if (intent == Intent.APPLY_RETURN) {
            return returnApplication(selected);
        }
        String text = intent == Intent.TRACKING
            ? card.parcels().isEmpty() ? "商家尚未同步运单号。" : "以下是商家已同步的运单信息。"
            : "以下是商家最近同步的订单状态。";
        return reply(text, "merchant", List.of(card), List.of(), null, null, selected.shop(), List.of());
    }

    private Reply returnApplication(Owned selected) {
        List<ReturnLine> lines = new ArrayList<>();
        var order = selected.order();
        if (Set.of("paid", "partially_refunded").contains(read(order, "financial_status")) && !order.hasNonNull("cancelled_at")) {
            for (var line : order.path("returnableLines")) {
                String id = read(line, "id");
                int quantity = returns.remaining(selected.shop(), selected.id(), id, line.path("quantity").asInt(0));
                if (quantity > 0) lines.add(new ReturnLine(id, read(line, "title"), quantity));
            }
        }
        String message = lines.isEmpty() ? "暂无可申请的商品，商家可能尚未同步发货明细。"
            : "请选择商品和退货数量，再确认提交给商家审核。";
        var draft = lines.isEmpty() ? null : new ReturnDraft(selected.shop(), selected.id(), read(order, "name"),
            List.copyOf(lines), selected.merchant().returnPolicy());
        return reply(message, "merchant", List.of(selected.card()), List.of(), null, draft, selected.shop(), List.of());
    }

    private Reply returnProgress(Authentication buyer, List<MerchantRegistry.Merchant> linked, Owned selected) {
        List<ReturnCard> cases = new ArrayList<>();
        for (var merchant : selected == null ? linked : List.of(selected.merchant())) {
            for (var row : returns.own(buyer, merchant.domain(), selected == null ? null : selected.id())) {
                cases.add(new ReturnCard(value(row, "id"), merchant.domain(), value(row, "orderNumber"),
                    returnState(value(row, "status")), ((Number) row.get("quantity")).intValue(), value(row, "updatedAt"),
                    value(row, "refundAmount"), value(row, "refundCurrency")));
            }
        }
        cases.sort(Comparator.comparing(ReturnCard::updatedAt).reversed());
        return reply(cases.isEmpty() ? "当前没有可查询的售后记录。" : "以下是已同步的合作店售后进度。",
            "merchant", selected == null ? List.of() : List.of(selected.card()), cases.stream().limit(10).toList(),
            null, null, selected == null ? null : selected.shop(), List.of());
    }

    private static String orderTitles(JsonNode order) {
        List<String> names = new ArrayList<>();
        for (var title : order.path("productTitles")) names.add(title.asString());
        if (names.isEmpty()) for (var line : order.path("returnableLines")) names.add(read(line, "title"));
        return String.join("、", names.stream().filter(name -> !name.isBlank()).distinct().limit(3).toList());
    }

    private static Reply message(String text, String action) {
        return reply(text, action, List.of(), List.of(), null, null, null, List.of());
    }

    private static Reply reply(String text, String action, List<OrderCard> orders, List<ReturnCard> returns,
                                SupportDraft support, ReturnDraft draft, String shop, List<MerchantRegistry.Shop> shops) {
        return new Reply(text, action, orders, returns, Map.of(), List.of(), support, draft, shop, shops);
    }

    private static OrderCard card(JsonNode order, MerchantRegistry.Shop shop) {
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
        return new OrderCard(read(order, "id"), shop.shop(), shop.name(), read(order, "name"), payment, fulfilment, List.copyOf(parcels));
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

package com.shopwise;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MerchantAssistantTest {
    @Test
    void distinguishesPurchaseQuestionsFromOwnedOrderActions() {
        assertNull(MerchantAssistant.intent("想找能寄杭州的阅读灯，多久能发货？"));
        assertEquals(MerchantAssistant.Intent.TRACKING, MerchantAssistant.intent("刚买的那盏灯发了吗？"));
        assertEquals(MerchantAssistant.Intent.APPLY_RETURN, MerchantAssistant.intent("两件里想退一件"));
        assertEquals(MerchantAssistant.Intent.ACCOUNT, MerchantAssistant.intent("我绑定了哪个账户？"));
        assertEquals(MerchantAssistant.Intent.RETURN, MerchantAssistant.intent("这笔订单退款多久到账？"));
    }
}

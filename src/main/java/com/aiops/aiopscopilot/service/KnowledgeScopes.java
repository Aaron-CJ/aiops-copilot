package com.aiops.aiopscopilot.service;

/**
 * 知识域常量：片段写入时作为 {@code scope} 元数据，检索时按域过滤。
 * <p>
 * 内部域只用于知识库问答；客服域既能被知识库问答召回（RAG 不传 scope，检索全库），
 * 也能被智能客服召回（只查客服域）。智能客服不能反向召回内部域，避免把员工制度、
 * 内部机密等信息通过客服通道泄露出去。
 */
public final class KnowledgeScopes {

    /** 内部制度、行政政策等仅员工可见的知识 */
    public static final String INTERNAL = "internal";

    /** 面向前台客服的产品使用指南、页面操作说明 */
    public static final String CUSTOMER_SERVICE = "cs";

    private KnowledgeScopes() {
    }
}

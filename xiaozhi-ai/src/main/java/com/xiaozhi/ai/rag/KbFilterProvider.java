package com.xiaozhi.ai.rag;

import java.util.List;

/**
 * 检索的「可见库」来源。由上层（server 模块）实现，把"这个用户能查哪些库"喂给 RAG 层。
 *
 * <p><b>为什么用接口反转</b>：{@code xiaozhi-ai} 是底层模块，不认识 MySQL、不认识登录会话
 * （Sa-Token 在 web 层）。让它反向依赖 {@code sys_knowledge_base} 会把分层彻底打穿
 * （架构测试 {@code ModuleBoundaryTest} 也会拦）。所以 RAG 层只声明"我需要一个库列表"，
 * 谁来算由上层决定。
 *
 * <p><b>没有实现时怎么办</b>：{@link RetrievalService} 用可选注入，取不到就退回
 * 改造前的 {@code scope/user_id} 口径 —— 单测、离线评估脚本都走这条路，
 * 不需要起 Spring 容器也能跑。
 */
public interface KbFilterProvider {

    /**
     * 当前用户检索时可用的库 id 列表。
     *
     * <p><b>返回空列表 = 什么都查不到</b>，调用方必须当"本轮无结果"处理并直接返回，
     * 绝不能把空列表当成"不过滤"——那等于把全库放开。
     *
     * @param userId 当前用户；{@code null} 表示未登录，实现方应只返回公共库
     */
    List<Long> visibleKbIds(Integer userId);
}

package com.xiaozhi.knowledge;

import lombok.Data;

/**
 * 创建知识库文档的元信息（文件本体走 multipart 的 {@code file} 部分，不在这里）。
 *
 * <p>注意：**没有 userId 字段**。归属人一律从登录会话取（{@code StpUtil.getLoginIdAsInt()}），
 * 前端传什么都不认，否则可以伪造归属、把资料挂到别人名下。
 *
 * <p>也没有 fileId：上传与入库已经合成一个请求，不再有"先落暂存区拿 fileId"这一步。
 */
@Data
public class KnowledgeCreateReq {

    /**
     * 目标知识库 id。可空。
     *
     * <p>为空时的落点（2026-12-01 起）：
     * <ul>
     *   <li>管理员 → 默认库 {@code 1}（校园公共资料）</li>
     *   <li>普通用户 → 自己名下的「我的私人资料」库，不存在则自动建一个</li>
     * </ul>
     * 这样旧前端（还不知道有 kbId）传上来的行为与改造前一致，不会 500。
     */
    private Long kbId;

    /** 归类，可空；空则用文件头部解析出的「来源栏目」，再空则「未分类」 */
    private String category;

    /**
     * 资料形态（2026-12-02 加）：用户上传时选的"这份资料长什么样"。
     *
     * <p>取值：{@code QA}（一问一答）/ {@code LAW}（分条制度）/ {@code TABLE}（表格为主）
     * / {@code GENERAL}（普通文章）。<b>可空，空 = 交给系统自动判定</b>，
     * 老前端不传也照常工作；未知值同样按自动处理，不报错。
     *
     * <p>这不是"切法配置"：它只回答"这是什么形态"，用哪套切法由程序按形态定死。
     */
    private String docType;

    /**
     * 可见性。
     *
     * @deprecated 2026-12-01 起<b>服务端不再读这个字段</b>：可见性由所属库的 scope 决定。
     *             保留它只是为了让旧前端不报错，传什么都不影响结果。
     */
    @Deprecated
    private String scope;

    /** 原文链接，可空 */
    private String url;

    /** 发布日期 yyyy-MM-dd，可空；空则用文件头部解析出的「发布日期」 */
    private String publishDate;

    /**
     * 来源：upload（用户上传，默认）/ scrape（网页抓取）/ import（批量导入）。
     *
     * <p>不传就一律记成 upload —— 以前就是这么写死的，但那样抓取脚本和批量导入
     * 的资料也会被标成"用户上传"，统计口径就不准了。抓取脚本传 scrape 即可。
     */
    private String sourceType;
}
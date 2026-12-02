/**
 * 知识库（RAG）相关类型。
 *
 * 与后端 `KnowledgeController` / `sys_knowledge_doc` 一一对应；
 * 分块表只存目录（heading / 字数），**不含正文** —— 正文在向量库与磁盘原文里。
 *
 * 2026-12-01 起「库」是归属、可见性与切法的唯一来源（表 `sys_knowledge_base`）：
 * 文档落在哪个库就继承那个库的规则，`scope` 字段降级为冗余展示，前端不再上传它。
 */

/** 可见性：private 仅本人可见，shared 所有人可见（由「库」决定，文档不再单独设） */
export type KnowledgeScope = 'private' | 'shared'

/** 处理状态 */
export type KnowledgeStatus = 'processing' | 'success' | 'failed'

/**
 * 知识库（一组文档的容器，对应后端 `KnowledgeBaseResp`）。
 *
 * 上传时选的就是它；一篇文档永远属于且只属于一个库。
 */
export interface KnowledgeBase {
  id: number
  name: string
  scope: KnowledgeScope
  /** 归属人；公共库为 0 */
  ownerId: number
  /** 后处理方式：AUTO / OVERLAP（2026-12-02 更名，旧值 NAIVE 等价）。不是"切法"本身 */
  chunkMethod: string
  chunkTokenNum?: number
  /** 重叠字符数（非 token） */
  chunkOverlap?: number
  description?: string
  /** 1-启用 0-停用 */
  enabled: number
  /** 库里文档数（后端现查现填，列表页直接显示"N 篇"） */
  docCount?: number
  createTime?: string
}

/** 文档（一份文件一行） */
export interface KnowledgeDoc {
  /** 账本自增主键（身份，永不变） */
  id: number
  /** 所属知识库 id（可见性、切法都跟着它走） */
  kbId?: number
  /** 所属知识库名（后端填充；为空时前端回退显示库 id，如「#7」） */
  kbName?: string
  /** 内容指纹（去重标识，跨环境同步用它匹配） */
  contentHash?: string
  title: string
  category?: string
  /** 用户上传时声明的形态：QA/LAW/TABLE/GENERAL；空=自动判定 */
  declaredType?: string
  /** 实际使用的形态；空=历史数据未记录 */
  docType?: string
  /** 冗余展示字段：与所属库的 scope 同步写入 */
  scope: KnowledgeScope
  sourceType: string
  fileName?: string
  filePath?: string
  url?: string
  publishDate?: string
  charCount: number
  chunkCount: number
  status: KnowledgeStatus
  errorMsg?: string
  userId: number
  /** 归属用户名（仅管理员列表由后端填充，普通用户列表为空） */
  ownerName?: string
  createTime?: string
  updateTime?: string
}

/** 分块目录（不含正文） */
export interface KnowledgeChunk {
  /** 分块自增主键 */
  id: number
  /** 所属文档 id */
  docId: number
  chunkIndex: number
  heading?: string
  charCount: number
}

/**
 * 上传并入库的入参（**不含 userId**，归属由后端从会话取）。
 *
 * 文件本体和元信息一起走同一个 multipart 请求 —— 不再有"先上传拿 fileId"那一步。
 *
 * `kbId` 为空表示"由后端按角色兜底"：管理员落默认公共库，普通用户落自己的
 * 「我的私人资料」（没有就自动建）。前端只在用户明确选库或角色有默认库时才传。
 */
export interface KnowledgeCreatePayload {
  file: File
  category?: string
  /** 目标知识库；不传走后端兜底规则 */
  kbId?: number
  url?: string
  /** yyyy-MM-dd */
  publishDate?: string
  /** 资料形态：QA/LAW/TABLE/GENERAL；不传=自动判定 */
  docType?: string
}

/** 创建成功后返回 */
export interface KnowledgeCreateResult {
  /** 账本自增主键 */
  id: number
  title: string
  charCount: number
  chunkCount: number
  scope: KnowledgeScope
  status: KnowledgeStatus
}

/** 统计 */
export interface KnowledgeStats {
  docCount: number
  successCount: number
  failedCount: number
  processingCount: number
  chunkCount: number
  charCount: number
}

/** 列表查询参数 */
export interface KnowledgeQueryParams {
  pageNo?: number
  pageSize?: number
  /** 按库筛选，为空表示不限 */
  kbId?: number
  category?: string
  status?: KnowledgeStatus | ''
  scope?: KnowledgeScope | ''
  keyword?: string
}

/** 详情返回（账本 + 分块目录，不含正文） */
export interface KnowledgeDetail {
  doc: KnowledgeDoc
  chunks: KnowledgeChunk[]
}

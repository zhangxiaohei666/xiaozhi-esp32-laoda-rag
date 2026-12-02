<template>
  <div class="knowledge-container">
    <!-- 统计 -->
    <a-row :gutter="16" class="stat-row">
      <a-col :xs="12" :md="6">
        <a-card :bordered="false" class="stat-card">
          <a-statistic :title="t('knowledge.statDocs')" :value="stats.docCount" />
        </a-card>
      </a-col>
      <a-col :xs="12" :md="6">
        <a-card :bordered="false" class="stat-card">
          <a-statistic :title="t('knowledge.statChunks')" :value="stats.chunkCount" />
        </a-card>
      </a-col>
      <a-col :xs="12" :md="6">
        <a-card :bordered="false" class="stat-card">
          <a-statistic :title="t('knowledge.statSuccess')" :value="stats.successCount" :value-style="{ color: '#3f8600' }" />
        </a-card>
      </a-col>
      <a-col :xs="12" :md="6">
        <a-card :bordered="false" class="stat-card">
          <a-statistic :title="t('knowledge.statFailed')" :value="stats.failedCount" :value-style="{ color: stats.failedCount > 0 ? '#cf1322' : undefined }" />
        </a-card>
      </a-col>
    </a-row>

    <!-- 筛选 -->
    <a-card class="search-card">
      <a-form layout="inline">
        <a-form-item :label="t('knowledge.category')">
          <a-select
            v-model:value="searchForm.category"
            :placeholder="t('common.all')"
            style="width: 160px"
            allow-clear
            @change="debouncedSearch"
          >
            <a-select-option v-for="c in categories" :key="c" :value="c">{{ c }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item :label="t('knowledge.status')">
          <a-select
            v-model:value="searchForm.status"
            :placeholder="t('common.all')"
            style="width: 140px"
            allow-clear
            @change="debouncedSearch"
          >
            <a-select-option value="success">{{ t('knowledge.statusSuccess') }}</a-select-option>
            <a-select-option value="processing">{{ t('knowledge.statusProcessing') }}</a-select-option>
            <a-select-option value="failed">{{ t('knowledge.statusFailed') }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item :label="t('knowledge.scope')">
          <a-select
            v-model:value="searchForm.scope"
            :placeholder="t('common.all')"
            style="width: 140px"
            allow-clear
            @change="debouncedSearch"
          >
            <a-select-option value="private">{{ t('knowledge.scopePrivate') }}</a-select-option>
            <a-select-option value="shared">{{ t('knowledge.scopeShared') }}</a-select-option>
          </a-select>
        </a-form-item>
        <a-form-item :label="t('knowledge.keyword')">
          <a-input
            v-model:value="searchForm.keyword"
            :placeholder="t('knowledge.keywordPlaceholder')"
            allow-clear
            style="width: 200px"
            @pressEnter="debouncedSearch"
          />
        </a-form-item>
        <a-form-item>
          <a-button type="primary" @click="debouncedSearch">
            <template #icon><SearchOutlined /></template>
            {{ t('common.search') }}
          </a-button>
        </a-form-item>
      </a-form>
    </a-card>

    <!-- 列表 -->
    <a-card :title="t('knowledge.docList')" :bordered="false" style="margin-top: 16px">
      <template #extra>
        <a-button v-permission="'system:knowledge:api:upload'" type="primary" @click="openUpload">
          <template #icon><UploadOutlined /></template>
          {{ t('knowledge.upload') }}
        </a-button>
      </template>

      <a-table
        class="ellipsis-table"
        :columns="columns"
        :data-source="dataSource"
        :loading="loading"
        :pagination="pagination"
        :scroll="{ x: 1260 }"
        row-key="id"
        @change="onTableChange"
      >
        <template #emptyText>
          <TableEmptyState :error="loadError" @retry="retryLoad" />
        </template>

        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'title'">
            <a-tooltip :title="record.title" placement="leftTop">
              <span class="ellipsis-text">{{ record.title }}</span>
            </a-tooltip>
          </template>

          <template v-else-if="column.key === 'category'">
            <a-tag v-if="record.category">{{ record.category }}</a-tag>
            <span v-else class="muted">{{ t('knowledge.uncategorized') }}</span>
          </template>

          <template v-else-if="column.key === 'docType'">
            <a-tag :color="record.declaredType ? 'green' : 'default'">
              {{ docTypeLabelOf(record.docType) }}
            </a-tag>
          </template>

          <template v-else-if="column.key === 'base'">
            <a-tag color="geekblue">{{ record.kbName || baseNameOf(record.kbId) }}</a-tag>
          </template>

          <template v-else-if="column.key === 'status'">
            <a-tooltip :title="record.errorMsg || ''">
              <a-tag :color="statusColor(record.status)">{{ statusText(record.status) }}</a-tag>
            </a-tooltip>
          </template>

          <template v-else-if="column.key === 'charCount'">
            {{ record.charCount ?? 0 }}
          </template>

          <template v-else-if="column.key === 'chunkCount'">
            {{ record.chunkCount ?? 0 }}
          </template>

          <template v-else-if="column.key === 'action'">
            <a-space>
              <a-button type="link" size="small" @click="showDetail(record)">
                {{ t('common.detail') }}
              </a-button>
              <a-popconfirm
                v-if="canDelete(record)"
                :title="t('knowledge.deleteConfirm')"
                :ok-text="t('common.confirm')"
                :cancel-text="t('common.cancel')"
                @confirm="handleDelete(record)"
              >
                <a-button v-permission="'system:knowledge:api:delete'" type="link" size="small" danger>
                  {{ t('common.delete') }}
                </a-button>
              </a-popconfirm>
            </a-space>
          </template>
        </template>
      </a-table>
    </a-card>

    <!-- 上传弹窗 -->
    <a-modal
      v-model:open="uploadVisible"
      :title="t('knowledge.uploadTitle')"
      :confirm-loading="ingesting"
      :ok-text="t('knowledge.startIngest')"
      :ok-button-props="{ disabled: !canSubmitUpload }"
      @ok="handleIngest"
    >
      <a-alert type="info" show-icon :message="t('knowledge.uploadTip')" style="margin-bottom: 16px" />

      <a-form layout="vertical">
        <a-form-item :label="t('knowledge.selectFile')" required>
          <a-upload
            :file-list="fileList"
            :max-count="1"
            :accept="fileValidators.knowledge.accept"
            :before-upload="beforeUpload"
            @remove="onRemoveFile"
          >
            <a-button>
              <template #icon><UploadOutlined /></template>
              {{ t('knowledge.chooseFile') }}
            </a-button>
          </a-upload>
          <div class="muted small">{{ t('knowledge.fileTip') }}</div>
        </a-form-item>

        <a-form-item :label="t('knowledge.category')" required>
          <a-input
            v-model:value="uploadForm.category"
            :placeholder="t('knowledge.categoryPlaceholder')"
          />
        </a-form-item>

        <a-form-item :label="t('knowledge.docType')" required>
          <a-select
            v-model:value="uploadForm.docType"
            :options="docTypeOptions"
            :placeholder="t('knowledge.docTypePlaceholder')"
          />
          <div class="muted small">{{ t('knowledge.docTypeTip') }}</div>
        </a-form-item>

        <a-form-item :label="t('knowledge.targetBase')">
          <a-select
            v-model:value="uploadForm.kbId"
            :options="uploadBaseOptions"
            :placeholder="t('knowledge.targetBasePlaceholder')"
            allow-clear
          >
            <template #notFoundContent>
              <span class="muted small">{{ t('knowledge.targetBaseEmpty') }}</span>
            </template>
          </a-select>
          <div class="muted small">{{ uploadBaseTip }}</div>
        </a-form-item>

        <a-form-item :label="t('knowledge.sourceUrl')">
          <a-input v-model:value="uploadForm.url" placeholder="https://" allow-clear />
        </a-form-item>

        <a-form-item :label="t('knowledge.publishDate')">
          <a-date-picker
            v-model:value="uploadForm.publishDate"
            value-format="YYYY-MM-DD"
            style="width: 100%"
          />
        </a-form-item>
      </a-form>
    </a-modal>

    <!-- 详情弹窗（分块目录，不含正文） -->
    <a-modal
      v-model:open="detailVisible"
      :title="t('knowledge.detailTitle')"
      :footer="null"
      width="720px"
    >
      <a-descriptions :column="2" bordered size="small">
        <a-descriptions-item :label="t('knowledge.columnTitle')" :span="2">
          {{ detailDoc?.title }}
        </a-descriptions-item>
        <a-descriptions-item :label="t('knowledge.category')">
          {{ detailDoc?.category || t('knowledge.uncategorized') }}
        </a-descriptions-item>
        <a-descriptions-item :label="t('knowledge.columnBase')">
          {{ baseNameOf(detailDoc?.kbId) }}
        </a-descriptions-item>
        <a-descriptions-item :label="t('knowledge.status')">
          {{ detailDoc ? statusText(detailDoc.status) : '' }}
        </a-descriptions-item>
        <a-descriptions-item :label="t('knowledge.charCountLabel')">
          {{ detailDoc?.charCount ?? 0 }}
        </a-descriptions-item>
        <a-descriptions-item v-if="detailDoc?.url" :label="t('knowledge.sourceUrl')" :span="2">
          <a :href="detailDoc.url" target="_blank" rel="noreferrer">{{ detailDoc.url }}</a>
        </a-descriptions-item>
        <a-descriptions-item v-if="detailDoc?.errorMsg" :label="t('knowledge.errorMsg')" :span="2">
          <span style="color: #cf1322">{{ detailDoc.errorMsg }}</span>
        </a-descriptions-item>
      </a-descriptions>

      <a-divider orientation="left">{{ t('knowledge.chunkList') }}</a-divider>
      <a-table
        :columns="chunkColumns"
        :data-source="detailChunks"
        :pagination="false"
        size="small"
        row-key="id"
      />
    </a-modal>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { useI18n } from 'vue-i18n'
import { message } from 'ant-design-vue'
import { SearchOutlined, UploadOutlined } from '@ant-design/icons-vue'
import type { TableColumnsType, UploadFile } from 'ant-design-vue'
import type {
  KnowledgeBase,
  KnowledgeChunk,
  KnowledgeDoc,
  KnowledgeQueryParams,
  KnowledgeStats,
} from '@/types/knowledge'
import {
  createKnowledgeDoc,
  deleteKnowledgeDoc,
  queryKnowledgeBases,
  queryKnowledgeCategories,
  queryKnowledgeDetail,
  queryKnowledgeDocs,
  queryKnowledgeStats,
} from '@/services/knowledge'
import { useTable } from '@/composables/useTable'
import TableEmptyState from '@/components/TableEmptyState.vue'
import { fileValidators } from '@/utils/fileValidators'
import { useUserStore } from '@/store/user'

const { t } = useI18n()
const userStore = useUserStore()

/** 删除按钮只对「本人上传」或「管理员」显示；普通用户看到别人的共享文档时不能出现删除按钮。 */
function canDelete(record: KnowledgeDoc): boolean {
  if (userStore.isAdmin) return true
  return record.userId === userStore.userInfo?.userId
}

// ---------------- 统计 ----------------
const stats = ref<KnowledgeStats>({
  docCount: 0,
  successCount: 0,
  failedCount: 0,
  processingCount: 0,
  chunkCount: 0,
  charCount: 0,
})

async function loadStats() {
  try {
    const res = await queryKnowledgeStats()
    if (res.data) {
      stats.value = res.data
    }
  } catch {
    // 统计失败不影响列表，保持旧值即可
  }
}

// ---------------- 归类下拉 ----------------
const categories = ref<string[]>([])

async function loadCategories() {
  try {
    const res = await queryKnowledgeCategories()
    categories.value = res.data || []
  } catch {
    categories.value = []
  }
}

// ---------------- 知识库列表（上传选库 + 列表把 kbId 翻成库名） ----------------
const bases = ref<KnowledgeBase[]>([])

async function loadBases() {
  try {
    const res = await queryKnowledgeBases()
    bases.value = res.data || []
  } catch {
    // 列表拿不到不阻断页面：上传时 kbId 留空，后端按角色兜底（管理员→公共库，普通用户→私人库）
    bases.value = []
  }
  // 打开弹窗时若默认值还没定（首次加载慢、用户直接点了上传），这里补一次；
  // 用户已经手选过就不覆盖
  if (uploadVisible.value && uploadForm.kbId == null) {
    uploadForm.kbId = defaultBaseId.value
  }
}

/**
 * 我能往里传的库。
 *
 * 与后端 `assertCanWriteKb` 同一套规则：管理员可写全部**启用**库；普通用户只能写自己名下的
 * 私有启用库（公共库只读）。这里先过滤掉，用户就不会选到一个必然被 403 拒绝的库。
 *
 * `bases` 现在会带上停用库（否则库主停用后找不到自己的库、没法恢复），
 * 所以停用库要在这里剔除 —— 它们不能作为上传落点。
 */
const writableBases = computed<KnowledgeBase[]>(() => {
  const enabled = bases.value.filter((b) => b.enabled !== 0)
  if (userStore.isAdmin) {
    return enabled
  }
  const me = userStore.userInfo?.userId
  return enabled.filter((b) => b.scope !== 'shared' && b.ownerId === me)
})

/**
 * 默认落点，与后端"不传 kbId"时的兜底保持一致：
 * - 管理员 → 1 号默认公共库（`getDefault()` 硬编码 `DEFAULT_ID`；不在可写列表再退第一个）
 * - 普通用户 → 自己 id 最小的私有库（`getOrCreatePrivate → findFirstPrivate` 的口径）
 * - 普通用户还没有私有库 → undefined，提交时不带 kbId，由后端自动创建
 */
const defaultBaseId = computed<number | undefined>(() => {
  if (userStore.isAdmin) {
    const def = writableBases.value.find((b) => b.id === 1)
    return def?.id ?? writableBases.value[0]?.id
  }
  const own = writableBases.value
    .filter((b) => b.ownerId === userStore.userInfo?.userId)
    .sort((a, b) => a.id - b.id)
  return own[0]?.id
})

/**
 * 下拉选项只标「归属」，不标切块方式。
 *
 * 切法、块长这些是程序里的内部概念（AGENTS.md §1：对所有人不可见，含管理员），
 * 这里只需要让人分清"公共库 / 我的私有库"。
 */
const uploadBaseOptions = computed(() =>
  writableBases.value.map((b) => {
    const suffix = t(
      b.scope === 'shared' ? 'knowledge.baseOptionShared' : 'knowledge.baseOptionPrivate',
    )
    return { value: b.id, label: `${b.name}${suffix}` }
  }),
)

/**
 * 资料形态选项（2026-12-02）：用大白话，不用 QA / LAW 这类术语。
 *
 * 用户不需要知道"切法"是什么，只需要回答"这份文件长什么样"。
 * 默认不选（走自动判定）——不确定就留空，系统自己判。
 */
const docTypeOptions = computed(() => [
  { value: 'QA', label: t('knowledge.docTypeQa') },
  { value: 'LAW', label: t('knowledge.docTypeLaw') },
  { value: 'TABLE', label: t('knowledge.docTypeTable') },
  { value: 'GENERAL', label: t('knowledge.docTypeGeneral') },
])

/** 枚举值 → 大白话；ONE 对用户就是"普通文章"（短到不用分），未记录单独提示 */
function docTypeLabelOf(value?: string): string {
  switch (value) {
    case 'QA':
      return t('knowledge.docTypeQa')
    case 'LAW':
      return t('knowledge.docTypeLaw')
    case 'TABLE':
      return t('knowledge.docTypeTable')
    case 'GENERAL':
    case 'ONE':
      return t('knowledge.docTypeGeneral')
    default:
      return t('knowledge.docTypeUnknown')
  }
}

const uploadBaseTip = computed(() => {
  if (userStore.isAdmin) {
    return t('knowledge.targetBaseTipAdmin')
  }
  if (writableBases.value.length === 0) {
    return t('knowledge.targetBaseTipAutoCreate')
  }
  return t('knowledge.targetBaseTipUser')
})

/** kbId → 库名；库列表没加载到时退化成 #id，总比空白强 */
function baseNameOf(kbId?: number): string {
  if (kbId == null) {
    return t('knowledge.baseUnknown')
  }
  return bases.value.find((b) => b.id === kbId)?.name ?? `#${kbId}`
}

// ---------------- 列表 ----------------
const searchForm = reactive<KnowledgeQueryParams>({
  category: undefined,
  status: '',
  scope: '',
  keyword: '',
})

const {
  loading,
  data: dataSource,
  loadData,
  loadError,
  pagination,
  onTableChange,
} = useTable<KnowledgeDoc, KnowledgeQueryParams>(queryKnowledgeDocs, () => searchForm)

function retryLoad() {
  loadData(queryKnowledgeDocs)
}

/** 搜索防抖：输入停顿后再请求，避免每敲一个字打一次后端 */
let searchTimer: ReturnType<typeof setTimeout> | null = null
function debouncedSearch() {
  if (searchTimer) {
    clearTimeout(searchTimer)
  }
  searchTimer = setTimeout(() => {
    loadData(queryKnowledgeDocs)
  }, 300)
}

const columns = computed<TableColumnsType>(() => {
  const base: TableColumnsType = [
    { title: t('knowledge.columnTitle'), dataIndex: 'title', key: 'title', width: 260 },
    { title: t('knowledge.category'), dataIndex: 'category', key: 'category', width: 120, align: 'center' },
    { title: t('knowledge.columnDocType'), dataIndex: 'docType', key: 'docType', width: 100, align: 'center' },
    { title: t('knowledge.columnBase'), dataIndex: 'kbId', key: 'base', width: 150, align: 'center' },
    { title: t('knowledge.status'), dataIndex: 'status', key: 'status', width: 100, align: 'center' },
    { title: t('knowledge.charCountLabel'), dataIndex: 'charCount', key: 'charCount', width: 90, align: 'center' },
    { title: t('knowledge.chunkCountLabel'), dataIndex: 'chunkCount', key: 'chunkCount', width: 80, align: 'center' },
    { title: t('common.createTime'), dataIndex: 'createTime', key: 'createTime', width: 170, align: 'center' },
  ]
  // 管理员看全局列表，加「归属人」列；普通用户只看自己的，无需这列
  if (userStore.isAdmin) {
    base.splice(1, 0, { title: t('knowledge.columnOwner'), dataIndex: 'ownerName', key: 'ownerName', width: 110, align: 'center' })
  }
  base.push({ title: t('table.action'), key: 'action', width: 140, align: 'center', fixed: 'right' })
  return base
})

const chunkColumns: TableColumnsType = [
  { title: t('knowledge.chunkIndex'), dataIndex: 'chunkIndex', width: 80, align: 'center' },
  { title: t('knowledge.chunkHeading'), dataIndex: 'heading' },
  { title: t('knowledge.charCountLabel'), dataIndex: 'charCount', width: 100, align: 'center' },
]

function statusText(status: string) {
  if (status === 'success') return t('knowledge.statusSuccess')
  if (status === 'failed') return t('knowledge.statusFailed')
  return t('knowledge.statusProcessing')
}

function statusColor(status: string) {
  if (status === 'success') return 'green'
  if (status === 'failed') return 'red'
  return 'blue'
}

// ---------------- 上传（两步式） ----------------
const uploadVisible = ref(false)
const ingesting = ref(false)
const selectedFile = ref<File | null>(null)
const fileList = ref<UploadFile[]>([])

const uploadForm = reactive<{
  category: string
  kbId: number | undefined
  url: string
  publishDate: string | undefined
  /** 资料形态：QA/LAW/TABLE/GENERAL；undefined = 自动判定 */
  docType: string | undefined
}>({
  category: '',
  kbId: undefined,
  url: '',
  publishDate: undefined,
  docType: undefined,
})

/**
 * 「开始入库」按钮是否可用。
 *
 * 文件 + 分类 + 结构三样齐了才让点。分类与结构是必填项（需求方案 7 / 10），
 * 这里先禁用一步，避免用户点了才弹提示。后端仍可空——那是给抓取脚本与旧前端的兜底。
 */
const canSubmitUpload = computed(
  () => !!selectedFile.value && !!uploadForm.category.trim() && !!uploadForm.docType,
)

function openUpload() {
  uploadForm.category = ''
  uploadForm.kbId = defaultBaseId.value
  uploadForm.url = ''
  uploadForm.publishDate = undefined
  uploadForm.docType = undefined
  selectedFile.value = null
  fileList.value = []
  uploadVisible.value = true
  // 每次开弹窗刷新库列表：期间可能新建/停用了库，用旧列表会选到不存在的库
  void loadBases()
}

/**
 * 只收下文件交给后面的「开始入库」，不在这里发请求：入库前要等用户确认归类与可见性。
 *
 * 格式与大小都走 `fileValidators.knowledge`，与 `:accept` 共用同一份扩展名清单 ——
 * 不在视图里写字面量，避免"选择器放行了、校验这一步又拦掉"。
 */
function beforeUpload(file: File) {
  const result = fileValidators.knowledge.validate(file)
  if (result !== true) {
    // 校验器只返回 i18n key，翻译与展示留给调用方（与音频/图片上传一致）
    message.error(t(result))
    return false
  }
  selectedFile.value = file
  fileList.value = [
    { uid: file.name, name: file.name, status: 'done', size: file.size } as UploadFile,
  ]
  return false
}

function onRemoveFile() {
  selectedFile.value = null
  fileList.value = []
}

async function handleIngest() {
  if (!selectedFile.value) {
    return
  }
  // 必填校验（界面约束）：分类与结构都必须填，缺一个不让提交。
  // 后端仍保持可空（null → 自动判定兜底），那是给抓取脚本与旧前端的兼容路径，
  // 校验只落在界面，见《知识库切块入库-需求方案》方案 7 / 方案 10。
  if (!uploadForm.category || !uploadForm.category.trim()) {
    message.warning(t('knowledge.categoryRequired'))
    return
  }
  if (!uploadForm.docType) {
    message.warning(t('knowledge.docTypeRequired'))
    return
  }
  ingesting.value = true
  try {
    // 一个请求搞定：文件 + 元信息一起 multipart 提交，后端校验 → 解析 → 入库
    // 可见性不再上传，由目标库决定；kbId 为空时后端按角色兜底
    const created = await createKnowledgeDoc({
      file: selectedFile.value,
      category: uploadForm.category || undefined,
      kbId: uploadForm.kbId,
      url: uploadForm.url || undefined,
      publishDate: uploadForm.publishDate,
      docType: uploadForm.docType,
    })
    if (created.code === 200) {
      message.success(
        t('knowledge.ingestSuccess', {
          chunks: created.data?.chunkCount ?? 0,
          chars: created.data?.charCount ?? 0,
        }),
      )
      uploadVisible.value = false
      loadData(queryKnowledgeDocs)
      loadStats()
      loadCategories()
      // 必须重拉库列表：普通用户首次上传时后端会顺手建「我的私人资料」，
      // 不刷新的话列表里新文档的「所属库」只能显示成 #7 这种裸 id
      void loadBases()
    } else {
      message.error(created.message || t('knowledge.ingestFailed'))
    }
  } catch {
    // 传输层错误由 request.ts 拦截器统一提示，这里只兜底
    message.error(t('knowledge.ingestFailed'))
  } finally {
    ingesting.value = false
  }
}

// ---------------- 详情 ----------------
const detailVisible = ref(false)
const detailDoc = ref<KnowledgeDoc | null>(null)
const detailChunks = ref<KnowledgeChunk[]>([])

async function showDetail(record: KnowledgeDoc) {
  try {
    const res = await queryKnowledgeDetail(record.id)
    if (res.code === 200 && res.data) {
      detailDoc.value = res.data.doc
      detailChunks.value = res.data.chunks || []
      detailVisible.value = true
    } else {
      message.error(res.message || t('common.loadDataFailed'))
    }
  } catch {
    message.error(t('common.loadDataFailed'))
  }
}

// ---------------- 删除 ----------------
async function handleDelete(record: KnowledgeDoc) {
  try {
    const res = await deleteKnowledgeDoc(record.id)
    if (res.code === 200) {
      message.success(t('knowledge.deleteSuccess'))
      loadData(queryKnowledgeDocs)
      loadStats()
    } else {
      message.error(res.message || t('knowledge.deleteFailed'))
    }
  } catch {
    message.error(t('knowledge.deleteFailed'))
  }
}

// ---------------- 初始化 ----------------
onMounted(() => {
  loadData(queryKnowledgeDocs)
  loadStats()
  loadCategories()
  loadBases()
})
</script>

<style scoped lang="scss">
.knowledge-container {
  padding: 0;
}

.stat-row {
  margin-bottom: 16px;
}

.stat-card {
  border-radius: 8px;
}

.search-card {
  border-radius: 8px;
}

.ellipsis-table :deep(.ellipsis-text) {
  display: inline-block;
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.muted {
  color: var(--ant-color-text-tertiary);
}

.small {
  font-size: 12px;
  margin-top: 4px;
}
</style>

<template>
  <a-card :bordered="false" class="voice-policy-card">
    <template #title>
      <div class="card-title">
        <span>{{ t('config.voicePolicy.title') }}</span>
        <a-tag color="blue">{{ t('config.voicePolicy.adminOnly') }}</a-tag>
      </div>
    </template>
    <template #extra>
      <a-space>
        <a-button type="primary" @click="openCreate">{{ t('config.voicePolicy.add') }}</a-button>
        <a-button :loading="loading" @click="load">{{ t('config.voicePolicy.refresh') }}</a-button>
      </a-space>
    </template>

    <p class="policy-hint">{{ t('config.voicePolicy.hint') }}</p>

    <a-spin :spinning="loading">
      <a-empty v-if="!loading && !voices.length" :description="t('config.voicePolicy.empty')" />

      <a-table
        v-else
        :data-source="voices"
        :columns="columns"
        :pagination="false"
        row-key="voiceId"
        size="middle"
        :scroll="{ x: 1180 }"
        :locale="{ emptyText: t('config.voicePolicy.empty') }"
      >
        <template #bodyCell="{ column, record }">
          <template v-if="column.key === 'label'">
            <div class="voice-label-cell">
              <span class="voice-label">{{ record.label }}</span>
              <a-tag v-if="record.privateDefault" color="gold">{{ t('config.voicePolicy.defaultTag') }}</a-tag>
            </div>
          </template>

          <template v-else-if="column.key === 'provider'">
            <a-tag>{{ providerLabel(record.provider) }}</a-tag>
          </template>

          <template v-else-if="column.key === 'value'">
            <span class="voice-value">{{ record.value }}</span>
          </template>

          <template v-else-if="column.key === 'type'">
            <a-tag :color="record.voiceType === 'cloned' ? 'purple' : 'default'">
              {{ typeLabel(record.voiceType) }}
            </a-tag>
          </template>

          <template v-else-if="column.key === 'cost'">
            <a-tag :color="record.costType === 'paid' ? 'orange' : 'green'">
              {{ costLabel(record.costType) }}
            </a-tag>
          </template>

          <template v-else-if="column.key === 'state'">
            <a-tooltip :title="record.privateDefault ? t('config.voicePolicy.defaultHint') : ''">
              <a-switch
                size="small"
                :checked="record.state === '1'"
                :disabled="record.privateDefault"
                checked-children="开"
                un-checked-children="关"
                @change="(checked: boolean | string | number) => changeState(record, Boolean(checked))"
              />
            </a-tooltip>
          </template>

          <template v-else-if="column.key === 'private'">
            <a-tooltip :title="record.privateDefault ? t('config.voicePolicy.defaultHint') : ''">
              <a-switch
                size="small"
                :checked="record.privateEnabled"
                :disabled="record.state !== '1' || record.privateDefault"
                checked-children="开"
                un-checked-children="关"
                @change="(checked: boolean | string | number) => changePrivate(record, Boolean(checked))"
              />
            </a-tooltip>
          </template>

          <template v-else-if="column.key === 'default'">
            <span v-if="record.privateDefault" class="default-mark">{{ t('config.voicePolicy.defaultTag') }}</span>
            <a-button
              v-else
              type="link"
              size="small"
              :disabled="record.state !== '1'"
              @click="setDefault(record)"
            >
              {{ t('config.voicePolicy.setDefault') }}
            </a-button>
          </template>

          <template v-else-if="column.key === 'sort'">
            {{ record.sort }}
          </template>

          <template v-else-if="column.key === 'actions'">
            <a-space>
              <a-button type="link" size="small" @click="openEdit(record)">
                {{ t('config.voicePolicy.edit') }}
              </a-button>
              <a-popconfirm
                :title="t('config.voicePolicy.confirmDelete', { name: record.label })"
                @confirm="remove(record)"
              >
                <a-button type="link" size="small" danger>
                  {{ t('config.voicePolicy.delete') }}
                </a-button>
              </a-popconfirm>
            </a-space>
          </template>
        </template>
      </a-table>
    </a-spin>

    <a-modal
      v-model:open="modalOpen"
      :title="editingId ? t('config.voicePolicy.modalEditTitle') : t('config.voicePolicy.modalCreateTitle')"
      :confirm-loading="saving"
      destroy-on-close
      @ok="submit"
      @cancel="closeModal"
    >
      <a-form layout="vertical">
        <a-form-item :label="t('config.voicePolicy.fieldProvider')" required>
          <a-input
            v-model:value="form.provider"
            :disabled="editingId !== null"
            :placeholder="t('config.voicePolicy.providerPlaceholder')"
          />
          <div class="field-hint">{{ t('config.voicePolicy.fieldProviderHint') }}</div>
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldValue')" required>
          <a-input
            v-model:value="form.voiceValue"
            :disabled="editingId !== null"
            :placeholder="t('config.voicePolicy.valuePlaceholder')"
          />
          <div class="field-hint">{{ t('config.voicePolicy.fieldValueHint') }}</div>
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldLabel')" required>
          <a-input v-model:value="form.label" :placeholder="t('config.voicePolicy.labelPlaceholder')" />
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldLanguage')">
          <a-input v-model:value="form.language" placeholder="zh-CN" />
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldType')">
          <a-radio-group v-model:value="form.voiceType">
            <a-radio value="standard">{{ t('config.voicePolicy.typeStandard') }}</a-radio>
            <a-radio value="cloned">{{ t('config.voicePolicy.typeCloned') }}</a-radio>
          </a-radio-group>
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldCost')">
          <a-radio-group v-model:value="form.costType">
            <a-radio value="free">{{ t('config.voicePolicy.costFree') }}</a-radio>
            <a-radio value="paid">{{ t('config.voicePolicy.costPaid') }}</a-radio>
          </a-radio-group>
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldSort')">
          <a-input-number v-model:value="form.sort" :min="0" style="width: 180px" />
          <div class="field-hint">{{ t('config.voicePolicy.fieldSortHint') }}</div>
        </a-form-item>

        <a-form-item :label="t('config.voicePolicy.fieldRemark')">
          <a-textarea v-model:value="form.remark" :rows="3" :placeholder="t('config.voicePolicy.remarkPlaceholder')" />
        </a-form-item>
      </a-form>
    </a-modal>
  </a-card>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { message } from 'ant-design-vue'
import { useI18n } from 'vue-i18n'
import {
  createVoice,
  deleteVoice,
  getVoicePolicy,
  updateVoice,
  updateVoicePolicy,
} from '@/services/config'
import type { VoicePolicyItem } from '@/types/config'

const { t } = useI18n()

interface VoiceForm {
  provider: string
  voiceValue: string
  label: string
  language: string
  voiceType: string
  costType: string
  sort: number | undefined
  remark: string
}

const loading = ref(false)
const saving = ref(false)
const voices = ref<VoicePolicyItem[]>([])
const modalOpen = ref(false)
const editingId = ref<number | null>(null)
const form = reactive<VoiceForm>(emptyForm())

const columns = computed(() => [
  { key: 'label', title: t('config.voicePolicy.columns.label'), width: 180 },
  { key: 'provider', title: t('config.voicePolicy.columns.provider'), width: 110 },
  { key: 'value', title: t('config.voicePolicy.columns.value'), width: 300 },
  { key: 'type', title: t('config.voicePolicy.columns.type'), width: 90 },
  { key: 'cost', title: t('config.voicePolicy.columns.cost'), width: 90 },
  { key: 'state', title: t('config.voicePolicy.columns.state'), width: 80 },
  { key: 'private', title: t('config.voicePolicy.columns.private'), width: 100 },
  { key: 'default', title: t('config.voicePolicy.columns.default'), width: 100 },
  { key: 'sort', title: t('config.voicePolicy.columns.sort'), width: 70 },
  { key: 'actions', title: t('config.voicePolicy.columns.actions'), width: 160 },
])

function emptyForm(): VoiceForm {
  return {
    provider: '',
    voiceValue: '',
    label: '',
    language: 'zh-CN',
    voiceType: 'standard',
    costType: 'free',
    sort: undefined,
    remark: '',
  }
}

function providerLabel(provider: string) {
  if (provider === 'edge') return '微软Edge'
  if (provider === 'aliyun') return '阿里云'
  return provider
}

function typeLabel(type: string) {
  return type === 'cloned'
    ? t('config.voicePolicy.typeCloned')
    : t('config.voicePolicy.typeStandard')
}

function costLabel(cost: string) {
  return cost === 'paid'
    ? t('config.voicePolicy.costPaid')
    : t('config.voicePolicy.costFree')
}

async function load() {
  loading.value = true
  try {
    const res = await getVoicePolicy()
    if (res.data) {
      voices.value = res.data.voices || []
    }
  } catch {
    // 拦截器已提示；保留空态，不阻塞 TTS 配置本身
  } finally {
    loading.value = false
  }
}

function openCreate() {
  editingId.value = null
  Object.assign(form, emptyForm())
  modalOpen.value = true
}

function openEdit(record: VoicePolicyItem) {
  editingId.value = record.voiceId
  Object.assign(form, {
    provider: record.provider,
    voiceValue: record.value,
    label: record.label,
    language: record.language || 'zh-CN',
    voiceType: record.voiceType || 'standard',
    costType: record.costType || 'free',
    sort: record.sort,
    remark: record.remark || '',
  })
  modalOpen.value = true
}

function closeModal() {
  modalOpen.value = false
  saving.value = false
}

async function submit() {
  if (!form.provider.trim()) {
    message.warning(t('config.voicePolicy.requiredProvider'))
    return
  }
  if (!form.voiceValue.trim()) {
    message.warning(t('config.voicePolicy.requiredValue'))
    return
  }
  if (!form.label.trim()) {
    message.warning(t('config.voicePolicy.requiredLabel'))
    return
  }

  saving.value = true
  try {
    if (editingId.value !== null) {
      await updateVoice(editingId.value, {
        label: form.label.trim(),
        language: form.language.trim(),
        voiceType: form.voiceType,
        costType: form.costType,
        sort: form.sort,
        remark: form.remark.trim(),
      })
      message.success(t('config.voicePolicy.updateSuccess'))
    } else {
      await createVoice({
        provider: form.provider.trim(),
        voiceValue: form.voiceValue.trim(),
        label: form.label.trim(),
        language: form.language.trim(),
        voiceType: form.voiceType,
        costType: form.costType,
        sort: form.sort,
        remark: form.remark.trim(),
      })
      message.success(t('config.voicePolicy.createSuccess'))
    }
    modalOpen.value = false
    await load()
  } catch {
    // 拦截器已提示，保留弹窗让管理员修改后重试
  } finally {
    saving.value = false
  }
}

async function changeState(record: VoicePolicyItem, checked: boolean) {
  try {
    await updateVoice(record.voiceId, { state: checked ? '1' : '0' })
    message.success(t('config.voicePolicy.stateSuccess'))
    await load()
  } catch {
    // 拦截器已提示；重新加载把开关拨回真实状态
    await load()
  }
}

async function changePrivate(record: VoicePolicyItem, checked: boolean) {
  try {
    await updateVoice(record.voiceId, { privateEnabled: checked ? '1' : '0' })
    message.success(t('config.voicePolicy.privateSuccess'))
    await load()
  } catch {
    await load()
  }
}

async function setDefault(record: VoicePolicyItem) {
  const enabled = new Set(
    voices.value
      .filter((voice) => voice.state === '1' && voice.privateEnabled)
      .map((voice) => voice.value),
  )
  enabled.add(record.value)
  try {
    await updateVoicePolicy({
      privateEnabled: [...enabled],
      privateDefault: record.value,
    })
    message.success(t('config.voicePolicy.defaultSuccess'))
    await load()
  } catch {
    // 拦截器已提示
  }
}

async function remove(record: VoicePolicyItem) {
  try {
    await deleteVoice(record.voiceId)
    message.success(t('config.voicePolicy.deleteSuccess'))
    await load()
  } catch {
    // 被角色引用时后端会返回原因，拦截器已提示
  }
}

onMounted(load)
</script>

<style scoped>
.voice-policy-card {
  margin-top: 16px;
}

.card-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.policy-hint {
  margin-bottom: 16px;
  color: rgba(0, 0, 0, 0.55);
}

.voice-label-cell {
  display: flex;
  align-items: center;
  gap: 6px;
}

.voice-label {
  font-weight: 500;
}

.voice-value {
  color: rgba(0, 0, 0, 0.65);
  font-size: 12px;
  word-break: break-all;
}

.default-mark {
  color: #d48806;
  font-weight: 500;
}

.field-hint {
  margin-top: 4px;
  color: rgba(0, 0, 0, 0.45);
  font-size: 12px;
}
</style>

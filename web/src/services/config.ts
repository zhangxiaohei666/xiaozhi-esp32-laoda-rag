import { http } from './request'
import api from './api'
import type {
  Config,
  ConfigQueryParams,
  VoiceCreatePayload,
  VoicePolicy,
  VoicePolicyItem,
  VoiceUpdatePayload,
} from '@/types/config'
import type { PlatformConfig } from '@/types/agent'
import type { VoiceOptions } from '@/types/role'

/**
 * 查询配置列表
 */
export function queryConfigs<T = Config>(params: Partial<ConfigQueryParams>) {
  return http.getPage<T>(api.config.root, params)
}

/**
 * 添加配置
 * @param confirmStorageSwitch 已确认换掉当前生效的对象存储会让历史文件不可访问
 */
export function addConfig<T = Config>(data: Partial<T>, confirmStorageSwitch = false) {
  return http.post(api.config.root, data, { params: { confirmStorageSwitch } })
}

/**
 * 更新配置
 * @param confirmStorageSwitch 已确认换掉当前生效的对象存储会让历史文件不可访问
 */
export function updateConfig<T extends { configId?: number } = Config>(data: Partial<T>, confirmStorageSwitch = false) {
  return http.put(`${api.config.root}/${data.configId}`, data, { params: { confirmStorageSwitch } })
}

/**
 * 删除配置
 *
 * @param confirmStorageSwitch 已确认删掉当前生效的对象存储配置会让历史文件不可访问
 */
export function deleteConfig(configId: number, confirmStorageSwitch = false) {
  return http.delete(`${api.config.root}/${configId}`, { confirmStorageSwitch })
}

/**
 * 测试配置（使用当前表单值，可能尚未保存）
 */
export function testConfig(data: Partial<Config>) {
  return http.post(api.config.test, data)
}

/**
 * 普通用户建角色可选音色（10 个精选，不返回任何凭据）
 */
export function getVoiceOptions() {
  return http.get<VoiceOptions>(api.config.voiceOptions)
}

/**
 * 管理员：私人角色可发音色策略（完整目录 + 当前开放集合 + 默认音色）
 */
export function getVoicePolicy() {
  return http.get<VoicePolicy>(api.config.voicePolicy)
}

/**
 * 管理员：保存私人角色可发音色策略
 */
export function updateVoicePolicy(data: Pick<VoicePolicy, 'privateEnabled' | 'privateDefault'>) {
  return http.put<VoicePolicy>(api.config.voicePolicy, data)
}

/**
 * 管理员：完整音色目录（含已下架、含未开放）
 */
export function getVoices() {
  return http.get<VoicePolicyItem[]>(api.config.voices)
}

/**
 * 管理员：新增音色
 */
export function createVoice(data: VoiceCreatePayload) {
  return http.post<VoicePolicyItem>(api.config.voices, data)
}

/**
 * 管理员：编辑音色（provider / voiceValue 不可改）
 */
export function updateVoice(voiceId: number, data: VoiceUpdatePayload) {
  return http.put<VoicePolicyItem>(api.config.voice(voiceId), data)
}

/**
 * 管理员：删除音色；被角色引用的会被后端拒绝，提示改用下架
 */
export function deleteVoice(voiceId: number) {
  return http.delete(api.config.voice(voiceId))
}

/**
 * 查询平台配置（智能体 / 音色克隆平台，返回的是 PlatformConfig 形状）
 */
export function queryPlatformConfig(configType: string, provider: string) {
  return queryConfigs<PlatformConfig>({ configType, provider } as Partial<ConfigQueryParams>)
}

/**
 * 添加平台配置
 */
export function addPlatformConfig(data: Partial<PlatformConfig>) {
  return addConfig<PlatformConfig>(data)
}

/**
 * 更新平台配置
 */
export function updatePlatformConfig(data: Partial<PlatformConfig>) {
  return updateConfig<PlatformConfig>(data)
}

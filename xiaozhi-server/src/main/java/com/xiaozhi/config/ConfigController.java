package com.xiaozhi.config;

import com.xiaozhi.server.web.BaseController;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.annotation.SaCheckPermission;
import com.xiaozhi.common.annotation.AuditLog;
import com.xiaozhi.common.annotation.CheckOwner;
import com.xiaozhi.common.model.bo.ConfigProbeResultBO;
import com.xiaozhi.common.model.bo.VoiceBO;
import com.xiaozhi.common.model.req.ConfigCreateReq;
import com.xiaozhi.common.model.req.ConfigPageReq;
import com.xiaozhi.common.model.req.ConfigTestReq;
import com.xiaozhi.common.model.req.ConfigUpdateReq;
import com.xiaozhi.common.model.req.VoiceCreateReq;
import com.xiaozhi.common.model.req.VoicePolicyReq;
import com.xiaozhi.common.model.req.VoiceUpdateReq;
import com.xiaozhi.common.model.resp.ConfigResp;
import com.xiaozhi.common.model.resp.VoiceOptionsResp;
import com.xiaozhi.common.model.resp.VoicePolicyResp;
import com.xiaozhi.common.model.resp.VoiceResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.web.ApiResponse;
import com.xiaozhi.config.service.VoiceService;
import com.xiaozhi.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;


/**
 * 配置管理
 * 
 * @author Joey
 * 
 */

@RestController
@RequestMapping("/api/config")
@Tag(name = "配置管理", description = "配置相关操作")
public class ConfigController extends BaseController {

    @Resource
    private ConfigAppService configAppService;

    @Resource
    private ConfigTestAppService configTestAppService;

    @Resource
    private VoiceOptionAppService voiceOptionAppService;

    @Resource
    private VoicePolicyService voicePolicyService;

    @Resource
    private VoiceService voiceService;

    /**
     * 普通用户建角色时可选的音色清单（10 个精选）。
     * <p>只校验登录，不要求配置管理权限：用户看不到 admin 的配置，但可以用白名单里的音色。
     */
    @GetMapping("/voice-options")
    @ResponseBody
    @SaCheckLogin
    @Operation(summary = "我的角色可选音色", description = "返回精选音色分组与公共默认音色，不包含任何凭据")
    public ApiResponse<VoiceOptionsResp> voiceOptions() {
        return ApiResponse.success(voiceOptionAppService.options());
    }

    /**
     * 音色目录（管理员）。
     *
     * <p>含已下架、含未开放，按 sort 升序；后台「音色管理」表格用它。
     */
    @GetMapping("/tts/voices")
    @ResponseBody
    @SaCheckPermission("system:config:api:list")
    @Operation(summary = "音色目录列表", description = "含已下架音色，供后台管理")
    public ApiResponse<List<VoiceResp>> voices() {
        return ApiResponse.success(voiceService.listAll().stream().map(ConfigController::toVoiceResp).toList());
    }

    /**
     * 新增音色（管理员）。
     *
     * <p>只建目录，不会自动开放给私人角色；开放策略在 /tts/voice-policy 保存。
     */
    @PostMapping("/tts/voices")
    @ResponseBody
    @SaCheckPermission("system:config:api:create")
    @AuditLog(module = "配置管理", operation = "新增音色")
    @Operation(summary = "新增音色")
    public ApiResponse<VoiceResp> createVoice(@Valid @RequestBody VoiceCreateReq req) {
        return ApiResponse.success(toVoiceResp(voiceService.create(toVoiceBO(req), CurrentUser.id())));
    }

    /**
     * 编辑音色（管理员）。provider 和 voiceValue 不允许改，避免已有角色失声。
     */
    @PutMapping("/tts/voices/{voiceId}")
    @ResponseBody
    @SaCheckPermission("system:config:api:update")
    @AuditLog(module = "配置管理", operation = "更新音色")
    @Operation(summary = "编辑音色")
    public ApiResponse<VoiceResp> updateVoice(@PathVariable Integer voiceId,
                                              @Valid @RequestBody VoiceUpdateReq req) {
        return ApiResponse.success(toVoiceResp(voiceService.update(voiceId, toVoiceBO(req), CurrentUser.id())));
    }

    /**
     * 删除音色（管理员）。被角色引用的音色拒绝删除，提示改下架。
     */
    @DeleteMapping("/tts/voices/{voiceId}")
    @ResponseBody
    @SaCheckPermission("system:config:api:delete")
    @AuditLog(module = "配置管理", operation = "删除音色")
    @Operation(summary = "删除音色")
    public ApiResponse<Void> deleteVoice(@PathVariable Integer voiceId) {
        voiceService.delete(voiceId);
        return ApiResponse.success("删除成功");
    }

    /**
     * 私人角色音色开放策略（管理员）。
     *
     * <p>返回完整目录 + 当前开放集合 + 默认音色，供「语音合成配置」页的音色管理表格。
     */
    @GetMapping("/tts/voice-policy")
    @ResponseBody
    @SaCheckPermission("system:config:api:list")
    @Operation(summary = "私人角色音色开放策略")
    public ApiResponse<VoicePolicyResp> voicePolicy() {
        return ApiResponse.success(toVoicePolicyResp(voicePolicyService.current()));
    }

    /**
     * 保存私人角色音色开放策略（管理员）。
     *
     * <p>校验规则在 {@link VoiceService#savePolicy}：至少 1 个开放、默认必须在开放集合里。
     * 保存成功立即生效，不需要重启。
     */
    @PutMapping("/tts/voice-policy")
    @ResponseBody
    @SaCheckPermission("system:config:api:update")
    @AuditLog(module = "配置管理", operation = "保存私人角色音色策略")
    @Operation(summary = "保存私人角色音色开放策略")
    public ApiResponse<VoicePolicyResp> updateVoicePolicy(@RequestBody VoicePolicyReq req) {
        VoicePolicyService.Policy saved =
            voicePolicyService.update(req.getPrivateEnabled(), req.getPrivateDefault(), CurrentUser.id());
        return ApiResponse.success(toVoicePolicyResp(saved));
    }

    private VoicePolicyResp toVoicePolicyResp(VoicePolicyService.Policy policy) {
        VoicePolicyResp resp = new VoicePolicyResp();
        resp.setPrivateEnabled(policy.getPrivateEnabled());
        resp.setPrivateDefault(policy.getPrivateDefault());
        resp.setVoices(voiceOptionAppService.catalog().stream().map(voice -> {
            VoicePolicyResp.VoiceItem item = new VoicePolicyResp.VoiceItem();
            item.setVoiceId(voice.getVoiceId());
            item.setProvider(voice.getProvider());
            item.setValue(voice.getVoiceValue());
            item.setLabel(voice.getLabel());
            item.setLanguage(voice.getLanguage());
            item.setVoiceType(voice.getVoiceType());
            item.setCostType(voice.getCostType());
            item.setState(voice.getState());
            item.setSort(voice.getSort());
            item.setRemark(voice.getRemark());
            item.setPrivateEnabled(Boolean.TRUE.equals(voice.getPrivateEnabled()));
            item.setPrivateDefault(Boolean.TRUE.equals(voice.getPrivateDefault()));
            return item;
        }).toList());
        return resp;
    }

    /**
     * Req → BO 的转换放在 server 层：xiaozhi-service 的架构规则禁止依赖 *Req DTO，
     * 也禁止 Service 直接吃 Controller 的入参对象。
     */
    private static VoiceBO toVoiceBO(VoiceCreateReq req) {
        VoiceBO bo = new VoiceBO();
        bo.setProvider(req.getProvider());
        bo.setVoiceValue(req.getVoiceValue());
        bo.setLabel(req.getLabel());
        bo.setLanguage(req.getLanguage());
        bo.setVoiceType(req.getVoiceType());
        bo.setCostType(req.getCostType());
        bo.setSort(req.getSort());
        bo.setRemark(req.getRemark());
        return bo;
    }

    /** 编辑：只填非 null 字段，Service 按「非 null 才覆盖」处理 */
    private static VoiceBO toVoiceBO(VoiceUpdateReq req) {
        VoiceBO bo = new VoiceBO();
        bo.setLabel(req.getLabel());
        bo.setLanguage(req.getLanguage());
        bo.setVoiceType(req.getVoiceType());
        bo.setCostType(req.getCostType());
        bo.setState(req.getState());
        if (req.getPrivateEnabled() != null) {
            String flag = req.getPrivateEnabled().trim();
            if (!"0".equals(flag) && !"1".equals(flag)) {
                throw new IllegalArgumentException("私人角色开放标记只能是 0 或 1");
            }
            bo.setPrivateEnabled("1".equals(flag));
        }
        bo.setSort(req.getSort());
        bo.setRemark(req.getRemark());
        return bo;
    }

    private static VoiceResp toVoiceResp(VoiceBO voice) {
        VoiceResp resp = new VoiceResp();
        resp.setVoiceId(voice.getVoiceId());
        resp.setProvider(voice.getProvider());
        resp.setValue(voice.getVoiceValue());
        resp.setLabel(voice.getLabel());
        resp.setLanguage(voice.getLanguage());
        resp.setVoiceType(voice.getVoiceType());
        resp.setCostType(voice.getCostType());
        resp.setState(voice.getState());
        resp.setPrivateEnabled(Boolean.TRUE.equals(voice.getPrivateEnabled()));
        resp.setPrivateDefault(Boolean.TRUE.equals(voice.getPrivateDefault()));
        resp.setSort(voice.getSort());
        resp.setRemark(voice.getRemark());
        resp.setCreateTime(voice.getCreateTime());
        resp.setUpdateTime(voice.getUpdateTime());
        return resp;
    }

    /**
     * 配置查询
     *
     * @param config
     * @return configList
     */
    @GetMapping("")
    @ResponseBody
    @SaCheckPermission("system:config:api:list")
    @Operation(summary = "根据条件查询配置", description = "返回配置信息列表")
    public ApiResponse<PageResult<ConfigResp>> list(@Valid ConfigPageReq req) {
        return ApiResponse.success(configAppService.page(req, CurrentUser.id()));
    }

    /**
     * 配置信息更新
     *
     * @param configId 配置ID
     * @param req 更新参数
     * @param confirmStorageSwitch 已确认换掉对象存储会让历史文件不可访问
     * @return
     */
    @PutMapping("/{configId}")
    @ResponseBody
    @SaCheckPermission("system:config:api:update")
    @CheckOwner(resource = "configWrite", id = "#configId")
    @AuditLog(module = "配置管理", operation = "更新配置")
    @Operation(summary = "更新配置信息", description = "更新LLM/STT/TTS配置；换掉当前生效的对象存储时先返回待确认，"
        + "带 confirmStorageSwitch=true 重发才执行")
    public ApiResponse<ConfigResp> update(@PathVariable Integer configId,
                                          @Valid @RequestBody ConfigUpdateReq req,
                                          @RequestParam(defaultValue = "false") boolean confirmStorageSwitch) {
        return ApiResponse.success(configAppService.update(configId, req, confirmStorageSwitch));
    }

    /**
     * 添加配置
     *
     * @param req 添加参数
     * @param confirmStorageSwitch 已确认换掉对象存储会让历史文件不可访问
     */
    @PostMapping("")
    @ResponseBody
    @SaCheckPermission("system:config:api:create")
    @AuditLog(module = "配置管理", operation = "创建配置")
    @Operation(summary = "添加配置信息", description = "添加新的LLM/STT/TTS配置；新增的对象存储配置直接设为默认时先返回待确认，"
        + "带 confirmStorageSwitch=true 重发才执行")
    public ApiResponse<ConfigResp> create(@Valid @RequestBody ConfigCreateReq req,
                                          @RequestParam(defaultValue = "false") boolean confirmStorageSwitch) {
        return ApiResponse.success(configAppService.create(req, CurrentUser.id(), confirmStorageSwitch));
    }

    /**
     * 测试配置
     *
     * @param req 测试参数（表单当前值，可能未保存）
     * @return
     */
    @PostMapping("/test")
    @ResponseBody
    @SaCheckPermission("system:config:api:list")
    @CheckOwner(resource = "config", id = "#req.configId")
    @Operation(summary = "测试配置", description = "使用当前表单参数测试模型配置是否可用")
    public ApiResponse<Void> test(@Valid @RequestBody ConfigTestReq req) {
        ConfigProbeResultBO result = configTestAppService.test(req, CurrentUser.id());
        return result.success() ? ApiResponse.success(result.message()) : ApiResponse.error(result.message());
    }

    /**
     * 删除配置信息
     *
     * @param configId 配置ID
     * @return
     */
    @DeleteMapping("/{configId}")
    @ResponseBody
    @SaCheckPermission("system:config:api:delete")
    @CheckOwner(resource = "configWrite", id = "#configId")
    @AuditLog(module = "配置管理", operation = "删除配置")
    @Operation(summary = "删除配置信息", description = "软删除指定配置")
    public ApiResponse<Void> delete(@PathVariable Integer configId,
                                   @RequestParam(defaultValue = "false") boolean confirmStorageSwitch) {
        configAppService.delete(configId, confirmStorageSwitch);
        return ApiResponse.success("删除成功");
    }
}

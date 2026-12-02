package com.orderai.workbench.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDateTime;

/**
 * EN: One row of the human operation-history timeline. old_value/new_value are parsed JSON objects
 * (never raw strings): unknown fields are preserved and a malformed legacy value degrades to null
 * rather than failing the whole page. operatorId / note may be null (no authenticated user yet, or
 * a status transition without a note).
 *
 * <p>中文：人工操作历史时间线的一行。old_value/new_value 是已解析的 JSON 对象（绝不是原始字符串）：未知字段 会被保留，损坏的历史值安全降级为
 * null，不会让整页失败。operatorId / note 可能为 null（当前无登录用户， 或状态流转没有备注）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record HandlingRecordItem(
    long id,
    @JsonProperty("inquiry_id") long inquiryId,
    @JsonProperty("operator_id") String operatorId,
    @JsonProperty("action_type") String actionType,
    @JsonProperty("old_value") JsonNode oldValue,
    @JsonProperty("new_value") JsonNode newValue,
    String note,
    @JsonProperty("created_at") LocalDateTime createdAt) {}

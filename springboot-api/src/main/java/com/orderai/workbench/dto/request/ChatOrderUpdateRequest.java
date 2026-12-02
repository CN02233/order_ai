package com.orderai.workbench.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;

/** EN: A null order id clears the current link. 中文：order_id 为 null 表示清空当前关联。 */
public record ChatOrderUpdateRequest(@JsonProperty("order_id") Long orderId) {}

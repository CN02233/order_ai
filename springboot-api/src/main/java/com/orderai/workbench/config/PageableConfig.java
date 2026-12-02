package com.orderai.workbench.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.web.config.PageableHandlerMethodArgumentResolverCustomizer;

/**
 * EN: Global pageable bounds. The application enables Spring Data web support explicitly with
 * VIA_DTO serialization, which makes Spring Boot's SpringDataWebAutoConfiguration back off; as a
 * result spring.data.web.pageable.* is not bound to the resolver. This customizer is consumed by
 * SpringDataWebConfiguration itself, so it applies to EVERY controller Pageable argument. The
 * per-endpoint @PageableDefault(size = ...) values remain the effective defaults.
 *
 * <p>中文：分页全局上限。应用显式启用了 VIA_DTO 的 Spring Data Web 支持，Spring Boot 的 SpringDataWebAutoConfiguration
 * 因此退避，spring.data.web.pageable.* 不会绑定到解析器。本自定义器由 SpringDataWebConfiguration 自身消费，对 所有 Controller 的
 * Pageable 参数统一生效；各端点 @PageableDefault(size = ...) 仍是实际默认值。
 */
@Configuration
public class PageableConfig {

  /** EN: Cap page size globally; 中文：全局限制每页最大条数。 */
  @Bean
  public PageableHandlerMethodArgumentResolverCustomizer maxPageSizeCustomizer() {
    return resolver -> resolver.setMaxPageSize(100);
  }
}

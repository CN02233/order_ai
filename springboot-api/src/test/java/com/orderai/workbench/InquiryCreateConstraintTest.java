package com.orderai.workbench;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderai.workbench.entity.Inquiry;
import com.orderai.workbench.repository.InquiryHandlingRecordRepository;
import com.orderai.workbench.repository.InquiryRepository;
import com.orderai.workbench.service.impl.InquiryServiceImpl;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

/** EN: Guards the error mapping for non-idempotency insert failures. 中文：保护非幂等键插入失败的错误映射。 */
class InquiryCreateConstraintTest {

  @Test
  void nonIdempotencyIntegrityFailureIsNotReportedAsConcurrentCreation() {
    InquiryRepository repo = mock(InquiryRepository.class);
    InquiryHandlingRecordRepository handlingRecords = mock(InquiryHandlingRecordRepository.class);
    when(repo.findByIdempotencyKey("constraint-key")).thenReturn(Optional.empty());
    when(repo.saveAndFlush(any(Inquiry.class)))
        .thenThrow(new DataIntegrityViolationException("Column 'category' cannot be null"));

    InquiryServiceImpl service =
        new InquiryServiceImpl(
            repo,
            handlingRecords,
            new ObjectMapper(),
            RestClient.builder(),
            "http://127.0.0.1:1",
            1,
            1);

    assertThatThrownBy(
            () ->
                service.create(
                    Map.of(
                        "customer_email", "customer@example.com",
                        "subject", "subject",
                        "body", "body"),
                    "constraint-key"))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            error -> {
              ResponseStatusException statusError = (ResponseStatusException) error;
              org.assertj.core.api.Assertions.assertThat(statusError.getStatusCode())
                  .isEqualTo(HttpStatus.BAD_REQUEST);
              org.assertj.core.api.Assertions.assertThat(statusError.getReason())
                  .isEqualTo("Inquiry violates a database constraint");
            });
  }
}

package com.hmdp.pharmacy.inventory;

import com.hmdp.dto.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@RequestMapping("/api/v1/admin/inventory/batches")
public class BatchRecallController {
    private final BatchRecallService recallService;

    public BatchRecallController(BatchRecallService recallService) {
        this.recallService = recallService;
    }

    public record RecallRequest(@NotNull @Positive Long storeId,
                                @NotBlank @Size(max = 64) String recallId,
                                @Size(max = 255) String reason) { }

    @PostMapping("/{batchId}/recall")
    public Result recall(@PathVariable @Positive long batchId, @Valid @RequestBody RecallRequest request) {
        return Result.ok(recallService.initiateAndProcessRecall(
                request.storeId(), batchId, request.recallId(), request.reason()));
    }
}

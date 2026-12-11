package com.cezar.inventory.product;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/products")
@Tag(name = "Produtos", description = "Cadastro e disponibilidade")
public class ProductController {

    private final ProductService service;

    public ProductController(ProductService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(summary = "Cadastrar produto com o estoque inicial")
    public ResponseEntity<ProductResponse> create(@Valid @RequestBody CreateProductRequest request) {
        Product p = service.create(request.sku(), request.name(), request.initialQuantity());
        return ResponseEntity.created(URI.create("/products/" + p.id())).body(ProductResponse.of(p));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Consultar produto e disponibilidade")
    public ProductResponse get(@PathVariable UUID id) {
        return ProductResponse.of(service.get(id));
    }

    @GetMapping
    @Operation(summary = "Listar produtos (paginado)")
    public ProductPage list(@RequestParam(defaultValue = "0") @Min(0) int page,
                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return new ProductPage(service.list(page, size).stream().map(ProductResponse::of).toList(), page, size, service.count());
    }

    @PostMapping("/{id}/restock")
    @Operation(summary = "Dar entrada de unidades no estoque")
    public ProductResponse restock(@PathVariable UUID id, @Valid @RequestBody RestockRequest request) {
        return ProductResponse.of(service.restock(id, request.quantity()));
    }

    public record CreateProductRequest(
            @NotBlank @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9._-]+", message = "use letras, números, ponto, hífen ou _") String sku,
            @NotBlank @Size(max = 200) String name,
            @NotNull @PositiveOrZero @Max(1_000_000) Integer initialQuantity) {
    }

    public record RestockRequest(@NotNull @Positive @Max(1_000_000) Integer quantity) {
    }

    public record ProductResponse(UUID id, String sku, String name, int onHand, int reserved, int available,
                                  Instant createdAt, Instant updatedAt) {
        static ProductResponse of(Product p) {
            return new ProductResponse(p.id(), p.sku(), p.name(), p.onHand(), p.reserved(), p.available(), p.createdAt(), p.updatedAt());
        }
    }

    public record ProductPage(List<ProductResponse> items, int page, int size, long total) {
    }
}

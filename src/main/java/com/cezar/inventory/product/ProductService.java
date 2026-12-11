package com.cezar.inventory.product;

import java.util.List;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import com.cezar.inventory.shared.BusinessException;
import com.cezar.inventory.shared.ErrorCode;

@Service
public class ProductService {

    private final ProductRepository products;

    public ProductService(ProductRepository products) {
        this.products = products;
    }

    public Product create(String sku, String name, int initialQuantity) {
        try {
            return products.insert(sku.trim(), name.trim(), initialQuantity);
        } catch (DuplicateKeyException e) {
            // Não faço "SELECT antes de INSERT": dois cadastros simultâneos passariam os dois pelo SELECT.
            // A constraint UNIQUE decide, e eu só traduzo o erro.
            throw new BusinessException(ErrorCode.DUPLICATE_SKU, "Já existe um produto com SKU " + sku.trim());
        }
    }

    public Product get(UUID id) {
        return products.findById(id).orElseThrow(() -> notFound(id));
    }

    public List<Product> list(int page, int size) {
        return products.findPage(page, size);
    }

    public long count() {
        return products.count();
    }

    public Product restock(UUID id, int quantity) {
        return products.restock(id, quantity).orElseThrow(() -> notFound(id));
    }

    public static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "Produto " + id + " não existe");
    }
}

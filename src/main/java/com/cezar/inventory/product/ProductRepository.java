package com.cezar.inventory.product;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Acesso ao estoque. A regra mais importante do projeto mora em {@link #tryReserve}: o teste
 * "tem estoque?" e a escrita "reserve" são UM único comando SQL, então não existe janela entre
 * ler e gravar em que outra requisição possa passar na frente.
 */
@Repository
public class ProductRepository {

    private static final RowMapper<Product> MAPPER = ProductRepository::map;
    private static final String COLUMNS = "id, sku, name, on_hand, reserved, created_at, updated_at";

    private final JdbcClient jdbc;

    public ProductRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Lança DuplicateKeyException se o SKU já existe (constraint UNIQUE). */
    public Product insert(String sku, String name, int onHand) {
        return jdbc.sql("INSERT INTO product (sku, name, on_hand) VALUES (:sku, :name, :onHand) RETURNING " + COLUMNS)
                .param("sku", sku)
                .param("name", name)
                .param("onHand", onHand)
                .query(MAPPER)
                .single();
    }

    public Optional<Product> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM product WHERE id = :id")
                .param("id", id)
                .query(MAPPER)
                .optional();
    }

    public List<Product> findPage(int page, int size) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM product ORDER BY created_at, id LIMIT :size OFFSET :offset")
                .param("size", size)
                .param("offset", (long) page * size)
                .query(MAPPER)
                .list();
    }

    public long count() {
        return jdbc.sql("SELECT count(*) FROM product").query(Long.class).single();
    }

    /**
     * Prende {@code quantity} unidades se houver disponível. Devolve false se não havia.
     * <p>
     * Por que funciona sob concorrência: o UPDATE trava a linha do produto. Dez requisições ao mesmo
     * tempo viram uma fila nessa linha. Quando uma termina, o PostgreSQL reavalia o WHERE da próxima
     * contra o valor já atualizado (é assim que o READ COMMITTED trata UPDATE de linha concorrente).
     * Com 5 unidades, as 5 primeiras passam e as 5 seguintes encontram {@code on_hand - reserved = 0}
     * e atualizam 0 linhas.
     */
    public boolean tryReserve(UUID productId, int quantity) {
        return jdbc.sql("""
                        UPDATE product
                           SET reserved = reserved + :q, updated_at = now()
                         WHERE id = :id AND on_hand - reserved >= :q
                        """)
                .param("id", productId)
                .param("q", quantity)
                .update() == 1;
    }

    /** Devolve unidades presas por uma reserva cancelada ou expirada. */
    public void release(UUID productId, int quantity) {
        jdbc.sql("UPDATE product SET reserved = reserved - :q, updated_at = now() WHERE id = :id")
                .param("id", productId)
                .param("q", quantity)
                .update();
    }

    /** Compra confirmada: as unidades deixam de estar reservadas e deixam de existir no estoque. */
    public void consume(UUID productId, int quantity) {
        jdbc.sql("UPDATE product SET reserved = reserved - :q, on_hand = on_hand - :q, updated_at = now() WHERE id = :id")
                .param("id", productId)
                .param("q", quantity)
                .update();
    }

    /** Entrada de mercadoria. Também é um UPDATE relativo (+=), nunca "ler, somar no Java e gravar". */
    public Optional<Product> restock(UUID productId, int quantity) {
        return jdbc.sql("UPDATE product SET on_hand = on_hand + :q, updated_at = now() WHERE id = :id RETURNING " + COLUMNS)
                .param("id", productId)
                .param("q", quantity)
                .query(MAPPER)
                .optional();
    }

    private static Product map(ResultSet rs, int row) throws SQLException {
        return new Product(
                rs.getObject("id", UUID.class),
                rs.getString("sku"),
                rs.getString("name"),
                rs.getInt("on_hand"),
                rs.getInt("reserved"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}

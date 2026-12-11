# ADR 002: JdbcClient em vez de JPA/Hibernate

**Status:** aceita

## Contexto

Spring Data JPA é o padrão mais comum em projetos Spring. Mas a parte mais importante deste serviço são três ou
quatro comandos SQL muito específicos (UPDATE condicional, transição de status condicional).

## Decisão

Usar `JdbcClient` (Spring 6.1+) com SQL escrito à mão, records imutáveis como modelo e Flyway para o schema.

## Por quê

- Com JPA, o caminho natural é `product = repo.findById(id); product.setReserved(product.getReserved() + q);
  repo.save(product)`. Isso é **exatamente** o "ler, alterar na memória, gravar" que causa a venda dupla. Daria para
  escrever `@Modifying @Query("UPDATE ...")`, mas aí o JPA não estaria ajudando em nada, e o cache de primeiro nível
  ficaria desatualizado depois do UPDATE.
- O SQL fica visível no código: quem revisa vê o `WHERE on_hand - reserved >= :q` e entende a regra sem conhecer as
  regras de dirty checking, flush e cache do Hibernate.
- O modelo é pequeno (2 tabelas, sem relacionamentos navegáveis), então o ganho do mapeamento automático seria baixo.

## Consequências

- (+) Comportamento previsível: cada método do repositório é exatamente um comando SQL.
- (−) Mapeamento manual de colunas (`RowMapper`) e SQL para manter. Aceitável com duas tabelas; num domínio grande,
  com muitos relacionamentos, JPA voltaria a fazer sentido para a parte que não é crítica de concorrência.

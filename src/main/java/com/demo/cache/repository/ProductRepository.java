package com.demo.cache.repository;

import com.demo.cache.model.Product;
import org.springframework.data.elasticsearch.repository.ElasticsearchRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Spring Data Elasticsearch repository — the L3 source of truth.
 *
 * In a real GCP deployment this would talk to an Elastic Cloud instance
 * or a self-managed ES cluster on GKE. Connection details live in
 * application.yml under spring.elasticsearch.uris.
 */
@Repository
public interface ProductRepository extends ElasticsearchRepository<Product, String> {

    List<Product> findByCategory(String category);

    List<Product> findByInStockTrue();
}

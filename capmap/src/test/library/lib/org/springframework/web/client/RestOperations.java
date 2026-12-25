package org.springframework.web.client;
/** Stands in for the real library, so that the test needs no download. */
public interface RestOperations { <T> T getForObject(String url, Class<T> type); }

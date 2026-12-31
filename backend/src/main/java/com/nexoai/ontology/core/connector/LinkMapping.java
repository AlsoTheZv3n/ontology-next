package com.nexoai.ontology.core.connector;

/**
 * Turns the ids in a field into links.
 *
 * @param field      source field with the id of the other object, or a list of ids
 * @param linkType   link type between this data source's object type and the other one
 * @param dataSource name of the data source that delivers the other object under this id; null for the same one
 * @param incoming   for a link type between objects of the same type: whether the other object is the
 *                   source of the link. Otherwise the direction follows from the types.
 * @param separator  for text with several ids
 */
public record LinkMapping(String field, String linkType, String dataSource, Boolean incoming, String separator) {}

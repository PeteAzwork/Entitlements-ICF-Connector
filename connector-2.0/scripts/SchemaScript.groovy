/*
 * SchemaScript.groovy — ICF Schema. Declares no object classes.
 *
 * The connector has no list of types or attributes of its own: the provisioner's objectTypes block is written
 * directly (Connector 2.0 Design.md §6.2) and each type's nativeType tells the scripts its entity kind and scope
 * archetype. The script exists only so the provisioner's schemaScriptFileName names a real file.
 */
builder.schema {
}

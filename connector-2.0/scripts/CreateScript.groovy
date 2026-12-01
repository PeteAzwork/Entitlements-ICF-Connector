/* CreateScript.groovy — ICF Create: POST the total document. Returns the Uid, which is the entity's ID. */
import groovyx.net.http.Method
import org.identityconnectors.framework.common.objects.Attribute
import org.identityconnectors.framework.common.objects.Name
import org.identityconnectors.framework.common.objects.Uid

def cfg = Ea2.config(configuration)
def type = Ea2.type(objectClass)

// The ID is __NAME__ (the harness may pass it separately as `id`), else __UID__.
Set<Attribute> attrs = new LinkedHashSet<Attribute>(attributes ?: [])
def named = attrs.find { it.name == Name.NAME }?.value?.find { it != null } ?:
    (binding.hasVariable('id') ? binding.getVariable('id') : null) ?:
    attrs.find { it.name == Uid.NAME }?.value?.find { it != null }
if (named == null) throw new org.identityconnectors.framework.common.exceptions.InvalidAttributeValueException('A create needs __NAME__ to give the entity its id')
String entityId = named.toString()

def response = Ea2.send(Ea2.client(binding, configuration), Method.POST, Ea2.ENTITIES, Ea2.payload(entityId, type, attrs))
Ea2.raise(response, 'CREATE', cfg)
log.ok('{0}', "created ${type.name} '${entityId}'".toString())
return new Uid(entityId)

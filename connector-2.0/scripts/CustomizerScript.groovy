/*
 * CustomizerScript.groovy — builds the HTTP client (Connector 2.0, barebones).
 * init: the API key from the encrypted password property goes in the X-API-KEY header (or apiKeyHeader), with timeouts.
 * decorate: wraps the client in the RESTClient the operation scripts use.
 */
import org.apache.http.impl.client.HttpClientBuilder

def scriptBinding = binding
def configurationOf = { candidate ->
    Ea2.prop(candidate, 'propertyBag') != null ? candidate : scriptBinding.getVariable('configuration')
}

customize {
    init { HttpClientBuilder builder ->
        Ea2.initClient(builder, configurationOf(delegate))
    }
    decorate { httpClient ->
        Ea2.restClient(httpClient, configurationOf(delegate))
    }
    release { ignored = null ->
        null
    }
}

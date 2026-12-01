/* TestScript.groovy — ICF Test: checks the optional settings, then an authenticated one-item search. */
import groovyx.net.http.Method

def cfg = Ea2.config(configuration)
def response = Ea2.send(Ea2.client(binding, configuration), Method.POST, Ea2.SEARCH, [pageSize: 1])
Ea2.raise(response, 'TEST', cfg)
null

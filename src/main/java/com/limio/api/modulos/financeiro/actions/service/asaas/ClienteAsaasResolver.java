package com.limio.api.modulos.financeiro.actions.service.asaas;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import com.limio.api.comum.portas.ConsultaCpfUsuario;
import com.limio.api.comum.portas.ConsultaDadosUsuario;
import com.limio.api.comum.portas.DadosUsuario;
import com.limio.api.modulos.financeiro.clienteasaas.ClienteAsaas;
import com.limio.api.modulos.financeiro.clienteasaas.ClienteAsaasService;
import com.limio.api.modulos.financeiro.excecao.GatewayIndisponivelException;

/**
 * Resolve o customer do Asaas de um usuário, criando no Asaas e cacheando em {@code cliente_asaas} se
 * ainda não existir (ETI-81). Compartilhado por {@link GatewayPagamentoAsaas} (cobrar) e
 * {@code TokenizarCartaoUseCase} (tokenizar) — os dois precisam do mesmo customer, senão o token
 * tokenizado não cobra depois (o Asaas vincula o token ao customer da tokenização).
 *
 * <p>Duas requisições do mesmo usuário ao mesmo tempo (assinar e cadastrar cartão) podem criar o customer
 * as duas: a segunda esbarra no índice único de {@code cliente_asaas.usuario_id} e passa a usar o customer
 * que a primeira gravou. O customer criado a mais fica sem uso no Asaas.
 */
@Component
@ConditionalOnProperty(name = "financeiro.gateway.provedor", havingValue = "asaas")
public class ClienteAsaasResolver {

    private static final Logger log = LoggerFactory.getLogger(ClienteAsaasResolver.class);

    private final AsaasClient asaasClient;
    private final ClienteAsaasService clienteAsaasService;
    private final ConsultaDadosUsuario consultaDadosUsuario;
    private final ConsultaCpfUsuario consultaCpfUsuario;

    public ClienteAsaasResolver(AsaasClient asaasClient, ClienteAsaasService clienteAsaasService,
            ConsultaDadosUsuario consultaDadosUsuario, ConsultaCpfUsuario consultaCpfUsuario) {
        this.asaasClient = asaasClient;
        this.clienteAsaasService = clienteAsaasService;
        this.consultaDadosUsuario = consultaDadosUsuario;
        this.consultaCpfUsuario = consultaCpfUsuario;
    }

    public String resolverOuCriar(UUID usuarioId) {
        return clienteAsaasService.buscarPorUsuario(usuarioId)
                .map(ClienteAsaas::getAsaasCustomerId)
                .orElseGet(() -> criarCliente(usuarioId));
    }

    private String criarCliente(UUID usuarioId) {
        String nome = consultaDadosUsuario.buscarPorId(usuarioId).map(DadosUsuario::nomeCompleto)
                .orElseThrow(GatewayIndisponivelException::naoProcessada);
        String cpf = consultaCpfUsuario.cpfDe(usuarioId).orElseThrow(GatewayIndisponivelException::naoProcessada);

        String asaasCustomerId = asaasClient.criarCliente(nome, cpf, usuarioId.toString());
        try {
            clienteAsaasService.salvar(ClienteAsaas.novo(usuarioId, asaasCustomerId));
            return asaasCustomerId;
        } catch (DataIntegrityViolationException e) {
            log.warn("customer Asaas do usuário {} criado em paralelo; {} fica sem uso", usuarioId, asaasCustomerId);
            return clienteAsaasService.buscarPorUsuario(usuarioId)
                    .map(ClienteAsaas::getAsaasCustomerId)
                    .orElseThrow(GatewayIndisponivelException::naoProcessada);
        }
    }
}

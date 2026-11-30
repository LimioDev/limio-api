package com.limio.api.modulos.financeiro.spec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import com.limio.api.comum.portas.ConsultaCpfUsuario;
import com.limio.api.comum.portas.ConsultaDadosUsuario;
import com.limio.api.comum.portas.DadosUsuario;
import com.limio.api.modulos.financeiro.actions.service.asaas.AsaasClient;
import com.limio.api.modulos.financeiro.actions.service.asaas.ClienteAsaasResolver;
import com.limio.api.modulos.financeiro.actions.service.asaas.GatewayPagamentoAsaas;
import com.limio.api.modulos.financeiro.clienteasaas.ClienteAsaas;
import com.limio.api.modulos.financeiro.clienteasaas.ClienteAsaasService;
import com.limio.api.modulos.financeiro.excecao.GatewayIndisponivelException;

/** Falhas antes do {@code /payments} no adaptador do Asaas: nada foi cobrado, então é "não processada". */
@ExtendWith(MockitoExtension.class)
class GatewayPagamentoAsaasTest {

    private static final UUID USUARIO_ID = UUID.randomUUID();

    @Mock
    private AsaasClient asaasClient;

    @Mock
    private ClienteAsaasResolver clienteAsaasResolver;

    @Mock
    private ClienteAsaasService clienteAsaasService;

    @Mock
    private ConsultaDadosUsuario consultaDadosUsuario;

    @Mock
    private ConsultaCpfUsuario consultaCpfUsuario;

    @Test
    void dadoFalhaInesperadaAoResolverOCustomer_quandoCobrar_entaoNaoProcessadaSemChamarPayments() {
        GatewayPagamentoAsaas gateway = new GatewayPagamentoAsaas(asaasClient, clienteAsaasResolver);
        when(clienteAsaasResolver.resolverOuCriar(USUARIO_ID)).thenThrow(new IllegalStateException("banco fora"));

        assertThatThrownBy(() -> gateway.cobrar(USUARIO_ID, "tok_abc", 2990, "BRL", "chave-1"))
                .isInstanceOfSatisfying(GatewayIndisponivelException.class,
                        e -> assertThat(e.cobrancaPodeTerOcorrido()).isFalse());
        verify(asaasClient, never()).cobrar(anyString(), anyString(), anyLong(), anyString());
    }

    @Test
    void dadoCustomerCriadoEmParalelo_quandoResolver_entaoUsaOQueJaFoiGravado() {
        ClienteAsaasResolver resolver = new ClienteAsaasResolver(asaasClient, clienteAsaasService,
                consultaDadosUsuario, consultaCpfUsuario);
        ClienteAsaas gravadoPelaOutraRequisicao = ClienteAsaas.novo(USUARIO_ID, "cus_primeiro");
        when(clienteAsaasService.buscarPorUsuario(USUARIO_ID))
                .thenReturn(Optional.empty(), Optional.of(gravadoPelaOutraRequisicao));
        when(consultaDadosUsuario.buscarPorId(USUARIO_ID))
                .thenReturn(Optional.of(new DadosUsuario("Rafael Souza", "rafael@exemplo.com", null, null)));
        when(consultaCpfUsuario.cpfDe(USUARIO_ID)).thenReturn(Optional.of("11144477735"));
        when(asaasClient.criarCliente("Rafael Souza", "11144477735", USUARIO_ID.toString())).thenReturn("cus_segundo");
        when(clienteAsaasService.salvar(any())).thenThrow(new DataIntegrityViolationException("uk_cliente_asaas_usuario_id"));

        assertThat(resolver.resolverOuCriar(USUARIO_ID)).isEqualTo("cus_primeiro");
    }
}

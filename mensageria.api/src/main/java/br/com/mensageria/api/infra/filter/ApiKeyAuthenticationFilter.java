package br.com.mensageria.api.infra.filter;

import br.com.mensageria.api.infra.entity.ApiClients;
import br.com.mensageria.api.infra.repository.ApiClientsRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

@Component
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {
    @Autowired
    private ApiClientsRepository apiClientsRepository;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        String apiKey = request.getHeader("X-Api-Key");
        if(apiKey != null && !apiKey.isEmpty()) {
            ApiClients apiClients = apiClientsRepository.findByApiKey(apiKey);
            if (apiClients != null) {
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                        apiClients.getNome(),
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_MERCHANT"))
                );
                authentication.setDetails(apiClients.getId());
                SecurityContextHolder.getContext().setAuthentication(authentication);
            }
        }else{
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            SecurityContextHolder.clearContext();
            return;
        }
        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();

        return path.startsWith("/swagger-ui") ||
                path.startsWith("/v3/api-docs");
    }
}

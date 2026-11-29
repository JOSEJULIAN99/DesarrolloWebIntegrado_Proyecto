import { Component, AfterViewInit, OnDestroy, ViewEncapsulation, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { Router, NavigationEnd } from '@angular/router';
import { Subscription, filter } from 'rxjs';
import { AuthService } from '../../services/auth.service';
import { CartService } from '../../services/cart.service';

@Component({
  selector: 'app-navbar',
  standalone: true,
  imports: [CommonModule],
  encapsulation: ViewEncapsulation.Emulated,
  styles: [`
    .nav-layout { row-gap: .75rem; }
    .nav-links { min-width: 0; }
    .nav-actions { row-gap: .5rem; }
    @media (min-width: 992px) {
      .nav-brand, .nav-actions { width: auto; }
      .nav-links { flex: 1 1 0; }
    }
  `],
  template: `
	<!-- START NAVBAR -->  
	<div id="navigation" class="fixed-top navbar-light bg-faded site-navigation">
		<div class="container-fluid px-xl-5 px-lg-4 px-3">
			<div class="row align-items-center justify-content-between flex-nowrap g-2">
				<div class="col-auto d-flex align-items-center">
					<div class="site-logo me-3">
						<a href="/" class="brand-logo-link">
							<span class="brand-icon"><i class="fa fa-graduation-cap"></i></span>
							<span class="brand-text">Gestión de Cursos</span>
						</a>          			        				
					</div>
				</div>
				<div class="col d-flex align-items-center justify-content-center">
					<div class="header_right">
						<nav id="main-menu">
							<ul>
								<li><a class="nav-link active" href="/"><i class="fa fa-home me-1"></i> Inicio</a></li>
								<li><a class="nav-link" href="/cursos"><i class="fa fa-book me-1"></i> Cursos</a></li>
								<li><a class="nav-link" href="/beneficios"><i class="fa fa-star me-1"></i> Beneficios</a></li>
								<li><a class="nav-link" href="/contacto"><i class="fa fa-envelope me-1"></i> Contacto</a></li>
							</ul>
						</nav>
						<div id="mobile_menu"></div>
					</div>
				</div>
				<div class="col-auto d-flex align-items-center justify-content-end gap-2">
					<div class="home_lc">
						<a href="/carrito" class="hlc" title="Ver Carrito de Matrícula" aria-label="Ver Carrito de Matrícula">
							<i class="fa fa-shopping-cart"></i>
							<span class="gactive is-empty" id="cart-nav-counter" style="display: none;">0</span>
						</a>
					</div>
					<div class="call_to_action" id="auth-buttons-nav">
						<a class="btn_one" href="/login">Ingresar</a>
						<a class="btn_two" href="/registro">Registrarse</a>
					</div>
				</div>
			</div>
		</div>
	</div> 	  
	<!-- END NAVBAR -->
  `
})
export class NavbarComponent implements AfterViewInit, OnDestroy {
  private router = inject(Router);
  private authService = inject(AuthService);
  private cartService = inject(CartService);
  private navSub?: Subscription;

  ngAfterViewInit(): void {
    this.syncNavbar();
    this.navSub = this.router.events
      .pipe(filter(e => e instanceof NavigationEnd))
      .subscribe(() => {
        setTimeout(() => this.syncNavbar(), 20);
      });
  }

  syncNavbar(): void {
    this.authService.updateNavbar();
    this.cartService.updateBadge();
  }

  ngOnDestroy(): void {
    this.navSub?.unsubscribe();
  }
}

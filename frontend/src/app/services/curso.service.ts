import { Injectable, inject } from '@angular/core';
import { APP_CONFIG, CursoModel } from './config.data';
import { ApiService } from './api.service';

@Injectable({
  providedIn: 'root'
})
export class CursoService {
  private api = inject(ApiService);
  private memCache: CursoModel[] | null = null;

  clearCache(): void {
    this.memCache = null;
    this.api.clearCache();
  }

  getCachedCursos(modalidad = 'TODOS'): CursoModel[] {
    let cursos = this.memCache;
    if (!cursos || cursos.length === 0) {
      try {
        const raw = localStorage.getItem('app_cursos_cache');
        if (raw) {
          const parsed = JSON.parse(raw);
          if (Array.isArray(parsed) && parsed.length > 0) {
            cursos = this.normalizeCursos(parsed);
            this.memCache = cursos;
          }
        }
      } catch (_) {}
    }
    if (!cursos || cursos.length === 0) {
      cursos = [...APP_CONFIG.INITIAL_COURSES];
    }
    return this.filterByModalidad(cursos, modalidad);
  }

  /** true solo si la ultima carga del catalogo vino del backend. */
  lastLoadFromBackend = false;

  async getCursos(modalidad = 'TODOS'): Promise<CursoModel[]> {
    let cursos: CursoModel[] = [];
    this.lastLoadFromBackend = false;
    try {
      const data = await this.api.request<any[]>('/cursos');
      if (Array.isArray(data) && data.length > 0) {
        this.lastLoadFromBackend = true;
        cursos = this.normalizeCursos(data);
        this.memCache = cursos;
        localStorage.setItem('app_cursos_cache', JSON.stringify(cursos));
      } else {
        cursos = this.getCachedCursos('TODOS');
      }
    } catch (error: any) {
      console.warn('[CursoService] Usando catálogo en caché local:', error?.message);
      cursos = this.getCachedCursos('TODOS');
    }

    return this.filterByModalidad(cursos, modalidad);
  }

  /** Consulta para el detalle: nunca confirma existencia con cache ni semillas. */
  async getCursoDetalle(id: string): Promise<CursoModel> {
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(id)) {
      throw Object.assign(new Error('Curso no encontrado'), { status: 404 });
    }
    const item = await this.api.request<any>(`/cursos/${encodeURIComponent(id)}`, { noCache: true });
    const numero = (value: unknown): boolean =>
      (typeof value === 'number' || (typeof value === 'string' && value.trim() !== ''))
      && Number.isFinite(Number(value)) && Number(value) >= 0;
    if (!item || typeof item.id !== 'string' || item.id.toLowerCase() !== id.toLowerCase()
        || typeof item.titulo !== 'string' || !item.titulo.trim()
        || !numero(item.precio) || !numero(item.aforoMaximo) || !numero(item.aforoDisponible)
        || !Number.isInteger(Number(item.aforoMaximo)) || !Number.isInteger(Number(item.aforoDisponible))
        || Number(item.aforoDisponible) > Number(item.aforoMaximo)) {
      throw Object.assign(new Error('Respuesta de curso invalida'), { status: 422 });
    }
    const texto = (value: unknown): string => typeof value === 'string' ? value : '';
    return {
      id: item.id, titulo: item.titulo, descripcion: texto(item.descripcion),
      precio: Number(item.precio), aforoMaximo: Number(item.aforoMaximo),
      aforoDisponible: Number(item.aforoDisponible), modalidad: texto(item.modalidad),
      horario: texto(item.horario), docente: texto(item.docente), imagen: texto(item.imagen),
      direccionClase: texto(item.direccionClase), aula: texto(item.aula),
      enlaceClase: texto(item.enlaceClase), estado: texto(item.estado),
      docenteId: texto(item.docenteId), fechaInicio: texto(item.fechaInicio), fechaFin: texto(item.fechaFin)
    };
  }

  async getCursoById(id: string): Promise<CursoModel> {
    try {
      const data = await this.api.request<any>(`/cursos/${id}`);
      if (data && data.id) {
        return this.normalizeSingleCurso(data, 0);
      }
    } catch (_) {
      console.warn(`[CursoService] Buscando curso ${id} en caché local.`);
    }

    const cached = this.getCachedCursos('TODOS');
    return cached.find(c => c.id === id) || APP_CONFIG.INITIAL_COURSES.find(c => c.id === id) || APP_CONFIG.INITIAL_COURSES[0];
  }

  filterByModalidad(cursos: CursoModel[], modalidad: string): CursoModel[] {
    if (!modalidad || modalidad === 'TODOS') return cursos;
    return cursos.filter(c => c.modalidad && c.modalidad.toUpperCase() === modalidad.toUpperCase());
  }


  // El aforo lo descuenta/libera solo pedidos-service (operacion interna, bloqueada en el gateway).

  async obtenerTodosAdmin(): Promise<CursoModel[]> {
    try {
      const data = await this.api.request<any[]>('/cursos/todos');
      return Array.isArray(data) ? this.normalizeCursos(data) : [];
    } catch (_) {
      return this.getCursos('TODOS');
    }
  }

  async obtenerCursosDocente(docenteId: string): Promise<CursoModel[]> {
    try {
      const data = await this.api.request<any[]>(`/cursos/docente/${docenteId}`);
      if (Array.isArray(data) && data.length > 0) {
        return this.normalizeCursos(data);
      }
    } catch (_) {}
    const todos = await this.getCursos('TODOS');
    const filtrados = todos.filter(c => c.docenteId === docenteId || c.docenteId === 'a0000000-0000-0000-0000-000000000002');
    return filtrados.length > 0 ? filtrados : todos;
  }

  async crearCurso(payload: any): Promise<any> {
    this.clearCache();
    return this.api.request('/cursos', {
      method: 'POST',
      body: payload
    });
  }

  async actualizarEnlace(cursoId: string, enlaceClase: string): Promise<any> {
    this.clearCache();
    return this.api.request(`/cursos/${cursoId}/enlace`, {
      method: 'PUT',
      body: { enlaceClase }
    });
  }

  async actualizarDatosClase(cursoId: string, datos: { modalidad?: string; direccionClase?: string; aula?: string; enlaceClase?: string }): Promise<any> {
    this.clearCache();
    return this.api.request(`/cursos/${cursoId}/datos-clase`, {
      method: 'PUT',
      body: datos
    });
  }

  async cambiarEstado(cursoId: string, nuevoEstado: string): Promise<any> {
    this.clearCache();
    return this.api.request(`/cursos/${cursoId}/estado?estado=${nuevoEstado}`, {
      method: 'PUT'
    });
  }

  // ==========================================
  // LIBRO DE CALIFICACIONES (GRADEBOOK 0-20)
  // ==========================================
  async obtenerCalificaciones(cursoId: string): Promise<any[]> {
    try {
      const data = await this.api.request<any[]>(`/cursos/calificaciones/curso/${cursoId}`);
      return Array.isArray(data) ? data : [];
    } catch (err: any) {
      console.warn(`[CursoService] No se pudieron cargar calificaciones de BD para curso ${cursoId}:`, err?.message);
      return [];
    }
  }

  async obtenerCalificacionEstudiante(cursoId: string, estudianteId: string): Promise<any | null> {
    try {
      return await this.api.request<any>(`/cursos/calificaciones/curso/${cursoId}/estudiante/${estudianteId}`);
    } catch (_) {
      return null;
    }
  }

  async guardarCalificacion(payload: {
    cursoId: string;
    estudianteId: string;
    ec1?: number | null;
    ec2?: number | null;
    proyectoFinal?: number | null;
    feedback?: string | null;
    docenteId?: string;
    actualizadoPor?: string;
  }): Promise<any> {
    return this.api.request('/cursos/calificaciones', {
      method: 'POST',
      body: payload
    });
  }

  // ==========================================
  // CONTROL DE ASISTENCIAS POR SESIÓN
  // ==========================================
  async obtenerAsistencias(cursoId: string, sesion?: number): Promise<any[]> {
    try {
      const path = sesion
        ? `/cursos/asistencias/curso/${cursoId}/sesion/${sesion}`
        : `/cursos/asistencias/curso/${cursoId}`;
      const data = await this.api.request<any[]>(path);
      return Array.isArray(data) ? data : [];
    } catch (err: any) {
      console.warn(`[CursoService] No se pudieron cargar asistencias de BD para curso ${cursoId}:`, err?.message);
      return [];
    }
  }

  async obtenerResumenAsistencias(cursoId: string): Promise<any[]> {
    try {
      const data = await this.api.request<any[]>(`/cursos/asistencias/curso/${cursoId}/resumen`);
      return Array.isArray(data) ? data : [];
    } catch (err: any) {
      console.warn(`[CursoService] No se pudo obtener resumen de asistencias para curso ${cursoId}:`, err?.message);
      return [];
    }
  }

  async guardarAsistenciasLote(payload: {
    cursoId: string;
    numeroSesion: number;
    fechaSesion: string;
    temaSesion?: string;
    registradoPor?: string;
    registros: Array<{
      estudianteId: string;
      estado: string; // 'P' | 'T' | 'FJ' | 'F'
      observaciones?: string;
    }>;
  }): Promise<any> {
    return this.api.request('/cursos/asistencias/lote', {
      method: 'POST',
      body: payload
    });
  }

  private normalizeCursos(list: any[]): CursoModel[] {
    return list.map((item, index) => this.normalizeSingleCurso(item, index));
  }

  private normalizeSingleCurso(item: any, index = 0): CursoModel {
    const images = [
      'assets/images/all-img/c1.png',
      'assets/images/all-img/c2.png',
      'assets/images/all-img/c3.png',
      'assets/images/all-img/c4.png',
      'assets/images/all-img/c5.png',
      'assets/images/all-img/c6.png'
    ];
    const seedMatch = APP_CONFIG.INITIAL_COURSES.find(c => c.id === item.id || c.titulo === item.titulo);

    return {
      id: item.id,
      titulo: item.titulo || 'Curso Especializado',
      descripcion: item.descripcion || 'Formación práctica con certificación oficial.',
      modalidad: item.modalidad || 'VIRTUAL',
      precio: Number(item.precio || 150.00),
      horario: item.horario || 'Horario flexible',
      fechaInicio: item.fechaInicio,
      fechaFin: item.fechaFin,
      aforoMaximo: item.aforoMaximo !== undefined ? item.aforoMaximo : 30,
      aforoDisponible: item.aforoDisponible !== undefined ? item.aforoDisponible : 15,
      enlaceClase: item.enlaceClase || (seedMatch ? seedMatch.enlaceClase : 'https://meet.google.com/abc-defg-hij'),
      direccionClase: item.direccionClase || (seedMatch ? seedMatch.direccionClase : 'Av. Universitaria 1234, Lima'),
      aula: item.aula || (seedMatch ? seedMatch.aula : 'Laboratorio 204'),
      estado: item.estado || 'PUBLICADO',
      docenteId: item.docenteId,
      docente: item.docente || (seedMatch ? seedMatch.docente : 'Docente Especialista'),
      imagen: item.imagen || (seedMatch ? seedMatch.imagen : images[index % images.length])
    };
  }
}
